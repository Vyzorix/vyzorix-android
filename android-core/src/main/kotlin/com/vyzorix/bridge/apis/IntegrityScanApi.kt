package com.vyzorix.bridge.apis

import android.content.Context
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hashes the paths that should not change quietly, and says what changed since last time.
 *
 * "Did anything on this device change that should not have" has no answer from the
 * package table alone: a replaced file inside a system app, a dropped binary in
 * `/data/local/tmp`, a modified configuration are all invisible there. A manifest of
 * path + size + SHA-256, compared with the previous run, is the cheapest honest answer.
 *
 * `snapshot` records a manifest, `diff` compares the two newest, and `verify` re-hashes
 * the same roots and answers with a single verdict — the form a scheduled check wants,
 * because it does not have to diff two files itself.
 *
 * Bounded by file count and bytes so it cannot run the device out of memory, and it
 * reports what it skipped rather than silently truncating.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SENSITIVE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object IntegrityScanApi : ApiHandler {
    const val NAME = "integrity_scan"

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            call.args["action"]
                ?.trim()
                ?.lowercase()
                .orEmpty()
        val context = call.context

        return when (action) {
            "snapshot" -> scan(context, call)
            "diff" -> diff(context)
            "verify" -> verify(context, call)
            "list" ->
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "list")
                        .put("snapshots", JSONArray(snapshots(context).map { it.name })),
                )
            else ->
                ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "unknown action $action; expected snapshot|diff|verify|list",
                )
        }
    }

    private fun scan(
        context: Context,
        call: ApiCall,
    ): ApiOutcome {
        val gate = ResourceGate.check(context, ResourceGate.Work.HEAVY)
        if (!gate.allow && !booleanArg(call.args["force"], default = false)) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "deferred")
                    .put("reasons", gate.toJson().optJSONArray("reasons")),
            )
        }

        val roots =
            call.args["roots"]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: DEFAULT_ROOTS

        // Coerced, not taken as given: `maxFiles` is the only thing standing between a
        // typo and hashing the whole device, and an unbounded ceiling is no ceiling.
        val maxFiles =
            (call.args["maxFiles"]?.trim()?.toIntOrNull() ?: MAX_FILES)
                .coerceIn(1, HARD_MAX_FILES)
        val maxBytes =
            (call.args["maxBytes"]?.trim()?.toLongOrNull() ?: MAX_BYTES)
                .coerceIn(1024L * 1024, HARD_MAX_BYTES)

        val entries = JSONObject()
        var hashed = 0
        var bytes = 0L
        var skipped = 0
        var unreadable = 0

        for (root in roots) {
            val file = File(root)
            if (!file.exists()) {
                skipped++

                continue
            }
            val files =
                if (file.isDirectory) {
                    runCatching { file.walkTopDown().filter { it.isFile }.toList() }.getOrDefault(
                        emptyList(),
                    )
                } else {
                    listOf(file)
                }

            for (candidate in files) {
                if (hashed >= maxFiles || bytes >= maxBytes) {
                    skipped++

                    continue
                }
                val digest = runCatching { sha256(candidate) }.getOrNull()
                if (digest == null) {
                    // A file that exists and cannot be read is evidence in itself: the
                    // earlier version dropped it silently, so a permissions change looked
                    // like "unchanged".
                    unreadable++

                    continue
                }

                entries.put(
                    candidate.absolutePath,
                    JSONObject()
                        .put("bytes", candidate.length())
                        .put("sha256", digest),
                )
                hashed++
                bytes += candidate.length()
            }
        }

        val snapshot = File(dir(context), snapshotName())
        snapshot.writeText(entries.toString())
        prune(context)

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "snapshot")
                .put("snapshot", snapshot.name)
                .put("hashed", hashed)
                .put("bytes", bytes)
                .put("skipped", skipped)
                .put("unreadable", unreadable)
                .put("roots", JSONArray(roots)),
        )
    }

    /**
     * Re-hashes the same roots and compares with the latest snapshot, returning a single
     * verdict. This is the form a scheduled check wants: "unchanged" or the list of paths
     * that moved, without the caller having to diff two files itself.
     */
    private fun verify(
        context: Context,
        call: ApiCall,
    ): ApiOutcome {
        val latest =
            snapshots(context).lastOrNull()
                ?: return ApiOutcome.ok(
                    JSONObject()
                        .put("result", "no_baseline")
                        .put("detail", "take a snapshot first"),
                )

        val baseline =
            runCatching { JSONObject(latest.readText()) }.getOrNull()
                ?: return ApiOutcome.fail(BridgeErrorKind.INTERNAL, "the snapshot is unreadable")
        val fresh = scan(context, call)
        val freshJson = runCatching { JSONObject(fresh.json ?: "") }.getOrNull()

        if (freshJson?.optString("result") == "deferred") return fresh

        val name = freshJson?.optString("snapshot").orEmpty()
        val current =
            runCatching { JSONObject(File(dir(context), name).readText()) }.getOrNull()
                ?: return ApiOutcome.fail(
                    BridgeErrorKind.INTERNAL,
                    "the new snapshot is unreadable",
                )

        val changed = JSONArray()
        val added = JSONArray()
        val removed = JSONArray()

        for (path in current.keys()) {
            val now = current.optJSONObject(path) ?: continue
            val before = baseline.optJSONObject(path)

            when {
                before == null -> added.put(path)
                before.optString("sha256") != now.optString("sha256") -> changed.put(path)
            }
        }
        for (path in baseline.keys()) {
            if (!current.has(path)) removed.put(path)
        }

        val ok = changed.length() == 0 && added.length() == 0 && removed.length() == 0

        return ApiOutcome.ok(
            JSONObject()
                .put("result", if (ok) "unchanged" else "changed")
                .put("ok", ok)
                .put("baseline", latest.name)
                .put("snapshot", name)
                .put("added", added)
                .put("removed", removed)
                .put("changed", changed)
                // Carried through so a truncated scan is visible: a run that stopped at
                // its file cap reports `unchanged` only for the paths it actually read.
                .put("hashed", freshJson?.optInt("hashed") ?: 0)
                .put("skipped", freshJson?.optInt("skipped") ?: 0)
                .put("unreadable", freshJson?.optInt("unreadable") ?: 0),
        )
    }

    private fun diff(context: Context): ApiOutcome {
        val files = snapshots(context)
        if (files.size < 2) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "insufficient")
                    .put("detail", "two snapshots are needed; take another with action=snapshot"),
            )
        }

        val previous =
            runCatching { JSONObject(files[files.size - 2].readText()) }.getOrNull()
                ?: return ApiOutcome.fail(
                    BridgeErrorKind.INTERNAL,
                    "the previous snapshot is unreadable",
                )
        val current =
            runCatching { JSONObject(files.last().readText()) }.getOrNull()
                ?: return ApiOutcome.fail(
                    BridgeErrorKind.INTERNAL,
                    "the latest snapshot is unreadable",
                )

        val added = JSONArray()
        val removed = JSONArray()
        val changed = JSONArray()

        for (path in current.keys()) {
            val now = current.optJSONObject(path) ?: continue
            val before = previous.optJSONObject(path)

            when {
                before == null -> added.put(path)
                before.optString("sha256") != now.optString("sha256") -> changed.put(path)
            }
        }
        for (path in previous.keys()) {
            if (!current.has(path)) removed.put(path)
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "diff")
                .put("from", files[files.size - 2].name)
                .put("to", files.last().name)
                .put("added", added)
                .put("removed", removed)
                .put("changed", changed),
        )
    }

    private fun dir(context: Context): File = File(context.filesDir, "integrity").apply { mkdirs() }

    /**
     * A snapshot name that sorts by time and cannot collide.
     *
     * Two scans in the same millisecond used to write the same file, so the baseline a
     * `verify` compared against was the run it had just made.
     */
    private fun snapshotName(): String {
        val suffix = System.nanoTime().toString().takeLast(NAME_SUFFIX_DIGITS)

        return "${System.currentTimeMillis()}-$suffix.json"
    }

    private fun snapshots(context: Context): List<File> =
        runCatching { dir(context).listFiles()?.sortedBy { it.name }.orEmpty() }
            .getOrDefault(emptyList())

    private fun prune(context: Context) {
        val files = snapshots(context)
        if (files.size > MAX_SNAPSHOTS) files.first().delete()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BridgeLimits.BUFFER_BYTES.toInt())
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }

        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private const val MAX_FILES = 500
    private const val MAX_BYTES = 32L * 1024 * 1024
    private const val MAX_SNAPSHOTS = 3

    /** The ceilings a caller cannot raise: a scan is bounded by the device, not by args. */
    private const val HARD_MAX_FILES = 5000

    /** Digits of `nanoTime` appended to a name, so two scans in one millisecond differ. */
    private const val NAME_SUFFIX_DIGITS = 6
    private const val HARD_MAX_BYTES = 256L * 1024 * 1024

    private val DEFAULT_ROOTS =
        listOf("/system/priv-app", "/system/app", "/data/local/tmp")
}
