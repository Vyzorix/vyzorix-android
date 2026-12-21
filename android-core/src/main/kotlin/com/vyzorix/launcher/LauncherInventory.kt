package com.vyzorix.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** One inventory answer: a full snapshot, or the delta since a cursor. */
data class InventorySnapshot(
    val inventoryId: String,
    val syncedAt: Long,
    val count: Int,
    val packages: List<IndexedPackage>,
    val removed: List<String>,
    val cursor: String,
)

/**
 * The cached package inventory, diffed against `PackageManager`.
 *
 * Activity Launcher's `PackageDataSource.sync()` is the model: compare what is
 * installed with what the cache holds by `versionCode`, delete what vanished, and
 * fill what is new. The difference is the audience — this answers a remote console
 * request that may have 200 ms, so a sync never blocks on a full component parse and
 * a repeat sync costs one `getInstalledPackages` walk.
 *
 * A sync is triggered by the package broadcasts and, lazily, by a request that finds
 * the index older than [STALE_AFTER_MS]. Both paths converge on [sync], which is
 * idempotent and serialised.
 */
class LauncherInventory private constructor(
    private val context: Context,
    private val index: LauncherIndex,
) {
    private val lastSync = AtomicLong(0)
    private val syncing = AtomicBoolean(false)
    private val watching = AtomicBoolean(false)

    /** The persisted index, for the recents/favourites surface. */
    fun store(): LauncherIndex = index

    /** The highest revision written, i.e. the cursor a caller should keep. */
    fun sync(): Long {
        if (!syncing.compareAndSet(false, true)) return index.revision()

        try {
            val revision = syncLocked()

            return revision
        } finally {
            syncing.set(false)
        }
    }

    /** Syncs when the index is older than [STALE_AFTER_MS], then answers. */
    fun snapshot(since: Long?): InventorySnapshot {
        val now = System.currentTimeMillis()
        if (now - lastSync.get() > STALE_AFTER_MS) sync()

        val cursorRevision = index.revision()
        val changed =
            if (since == null) {
                index.liveRows()
            } else {
                index.changesSince(since)
            }
        val removed =
            if (since == null) {
                emptyList()
            } else {
                changed.filter { it.removedAt != null }.map { it.packageName }
            }

        return InventorySnapshot(
            inventoryId = index.inventoryId(),
            syncedAt = lastSync.get(),
            count = index.liveCount(),
            packages = changed.filter { it.removedAt == null },
            removed = removed,
            cursor = cursorRevision.toString(),
        )
    }

    /**
     * Registers the package broadcast receiver once.
     *
     * The receiver only marks the index stale and syncs off the main thread: a
     * broadcast arrives while the device is installing something, and doing the walk
     * inline would make the install wait for it.
     */
    fun ensureWatching() {
        if (!watching.compareAndSet(false, true)) return

        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
        runCatching {
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(
                        receiverContext: Context,
                        intent: Intent,
                    ) {
                        lastSync.set(0)
                        thread(name = "vyzorix-launcher-index") {
                            runCatching { forContext(receiverContext).sync() }
                        }
                    }
                },
                filter,
            )
        }.onFailure {
            // A refused registration (a restricted context, a test) leaves the lazy
            // path in place: the next request syncs, so the index is still correct,
            // only less prompt.
            watching.set(false)
        }
    }

    private fun syncLocked(): Long {
        val pm = context.packageManager
        val now = System.currentTimeMillis()
        val existing = index.rows().associateBy { it.packageName }
        val installed =
            runCatching { pm.getInstalledPackages(PackageQueryFlags.packages(true)) }
                .getOrDefault(emptyList())
        var revision = index.revision()
        val seen = HashSet<String>(installed.size)

        for (info in installed) {
            val app = info.applicationInfo ?: continue
            val packageName = info.packageName
            seen += packageName

            val versionCode = versionCodeOf(info)
            val label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(packageName)
            val enabled = app.enabled
            val system = app.flags and ApplicationInfo.FLAG_SYSTEM != 0
            val previous = existing[packageName]
            // A hash costs a render, so it is only recomputed when the package changed.
            val iconHash =
                if (previous != null &&
                    previous.versionCode == versionCode &&
                    previous.iconHash != null
                ) {
                    previous.iconHash
                } else {
                    LauncherIconStore.hashOf(pm, packageName, versionCode)
                }

            val unchanged =
                previous != null &&
                    previous.removedAt == null &&
                    previous.versionCode == versionCode &&
                    previous.label == label &&
                    previous.enabled == enabled &&
                    previous.iconHash == iconHash

            if (unchanged) continue

            revision += 1
            index.upsert(
                IndexedPackage(
                    packageName = packageName,
                    label = label,
                    versionCode = versionCode,
                    enabled = enabled,
                    system = system,
                    iconHash = iconHash,
                    addedAt = previous?.addedAt?.takeIf { previous.removedAt == null } ?: now,
                    removedAt = null,
                    revision = revision,
                ),
                revision,
            )
        }

        for (previous in existing.values) {
            if (previous.removedAt == null && previous.packageName !in seen) {
                revision += 1
                index.markRemoved(previous.packageName, now, revision)
            }
        }

        index.setRevision(revision)
        index.pruneTombstones(now - TOMBSTONE_TTL_MS, TOMBSTONE_KEEP)
        lastSync.set(now)

        return revision
    }

    companion object {
        /** How old the index may be before a request refreshes it. */
        const val STALE_AFTER_MS = 5_000L

        private const val TOMBSTONE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val TOMBSTONE_KEEP = 200

        @Volatile
        private var instance: LauncherInventory? = null

        fun forContext(context: Context): LauncherInventory =
            instance ?: synchronized(this) {
                instance ?: LauncherInventory(
                    context.applicationContext,
                    LauncherIndex(context.applicationContext),
                ).also { instance = it }
            }
    }
}

/** `longVersionCode` from API 28; the deprecated field below it. */
internal fun versionCodeOf(info: PackageInfo): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
    }
