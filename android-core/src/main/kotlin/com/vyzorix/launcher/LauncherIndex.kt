package com.vyzorix.launcher

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/** One row of the launcher's package index. */
data class IndexedPackage(
    val packageName: String,
    val label: String,
    val versionCode: Long,
    val enabled: Boolean,
    val system: Boolean,
    val iconHash: String?,
    val addedAt: Long,
    val removedAt: Long?,
    val revision: Long,
)

/** One recent or favourite row. */
data class HistoryEntry(
    val packageName: String,
    val activity: String?,
    val label: String,
    val at: Long,
    val count: Long = 0,
)

/**
 * The device-side index the launcher reads.
 *
 * ## Why a database rather than a per-request `PackageManager` walk
 *
 * `packages_dump` OOM-killed a 1.8 GB device by parsing every component of every
 * package per call. The launcher surface exists because of that, and the index is
 * the same lesson one step further: a package list is a *snapshot*, so it is built
 * incrementally, diffed by `versionCode`, and served from here. A row carries only
 * what a launcher needs — never a component list.
 *
 * ## Revisions, not timestamps
 *
 * `since` is an opaque cursor: the highest revision the caller has seen. Every
 * change bumps it, so a client that polls with its last cursor receives exactly the
 * additions, changes and removals since then, with no clock skew between device and
 * browser. Removals are tombstones (`removed_at` set) so a removal can be reported
 * once and then pruned.
 *
 * Recents and favourites are device facts, not browser facts, so they live here
 * too: one list that follows the user between browsers.
 */
class LauncherIndex(
    context: Context,
) : SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE packages (
                package_name TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                version_code INTEGER NOT NULL,
                enabled INTEGER NOT NULL,
                system INTEGER NOT NULL,
                icon_hash TEXT,
                added_at INTEGER NOT NULL,
                removed_at INTEGER,
                revision INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX packages_revision ON packages(revision)")
        db.execSQL(
            """
            CREATE TABLE recents (
                package_name TEXT NOT NULL,
                activity TEXT NOT NULL,
                label TEXT NOT NULL,
                at INTEGER NOT NULL,
                count INTEGER NOT NULL,
                PRIMARY KEY (package_name, activity)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE favourites (
                package_name TEXT NOT NULL,
                activity TEXT NOT NULL,
                label TEXT NOT NULL,
                at INTEGER NOT NULL,
                PRIMARY KEY (package_name, activity)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }

    override fun onUpgrade(
        db: SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int,
    ) {
        // The index is derived data: rebuilding it costs one sync, so a schema change
        // drops and recreates rather than migrating. Recents and favourites are the
        // only irreplaceable rows and they are recreated with the rest.
        db.execSQL("DROP TABLE IF EXISTS packages")
        db.execSQL("DROP TABLE IF EXISTS recents")
        db.execSQL("DROP TABLE IF EXISTS favourites")
        db.execSQL("DROP TABLE IF EXISTS meta")
        onCreate(db)
    }

    /** A stable identifier for this index, so a client can tell a reset from a change. */
    fun inventoryId(): String =
        readMeta(META_INVENTORY_ID) ?: synchronized(this) {
            readMeta(META_INVENTORY_ID) ?: UUID.randomUUID().toString().also {
                writeMeta(META_INVENTORY_ID, it)
            }
        }

    /** The highest revision written so far. */
    fun revision(): Long = readMeta(META_REVISION)?.toLongOrNull() ?: 0L

    fun setRevision(revision: Long) {
        writeMeta(META_REVISION, revision.toString())
    }

    fun rows(): List<IndexedPackage> =
        readableDatabase
            .query("packages", null, null, null, null, null, "package_name ASC")
            .use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.toIndexedPackage())
                }
            }

    fun liveRows(): List<IndexedPackage> = rows().filter { it.removedAt == null }

    fun liveCount(): Int =
        readableDatabase
            .rawQuery(
                "SELECT COUNT(*) FROM packages WHERE removed_at IS NULL",
                null,
            ).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }

    /** Rows touched after [revision], tombstones included. */
    fun changesSince(revision: Long): List<IndexedPackage> =
        readableDatabase
            .query(
                "packages",
                null,
                "revision > ?",
                arrayOf(revision.toString()),
                null,
                null,
                "package_name ASC",
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.toIndexedPackage())
                }
            }

    fun upsert(
        entry: IndexedPackage,
        revision: Long,
    ) {
        val values =
            ContentValues().apply {
                put("package_name", entry.packageName)
                put("label", entry.label)
                put("version_code", entry.versionCode)
                put("enabled", if (entry.enabled) 1 else 0)
                put("system", if (entry.system) 1 else 0)
                put("icon_hash", entry.iconHash)
                put("added_at", entry.addedAt)
                put("removed_at", entry.removedAt)
                put("revision", revision)
            }
        writableDatabase.insertWithOnConflict(
            "packages",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun markRemoved(
        packageName: String,
        at: Long,
        revision: Long,
    ) {
        val values =
            ContentValues().apply {
                put("removed_at", at)
                put("revision", revision)
            }
        writableDatabase.update("packages", values, "package_name = ?", arrayOf(packageName))
    }

    /** Drops tombstones older than [before], keeping the newest [keep] of them. */
    fun pruneTombstones(
        before: Long,
        keep: Int,
    ) {
        writableDatabase.delete(
            "packages",
            "removed_at IS NOT NULL AND removed_at < ? AND package_name NOT IN " +
                "(SELECT package_name FROM packages WHERE removed_at IS NOT NULL " +
                "ORDER BY removed_at DESC LIMIT ?)",
            arrayOf(before.toString(), keep.toString()),
        )
    }

    // ---- recents and favourites -------------------------------------------

    fun recordRecent(
        packageName: String,
        activity: String,
        label: String,
        at: Long,
        limit: Int,
    ) {
        val db = writableDatabase
        val existing =
            db
                .query(
                    "recents",
                    arrayOf("count"),
                    "package_name = ? AND activity = ?",
                    arrayOf(packageName, activity),
                    null,
                    null,
                    null,
                ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

        val values =
            ContentValues().apply {
                put("package_name", packageName)
                put("activity", activity)
                put("label", label)
                put("at", at)
                put("count", existing + 1)
            }
        db.insertWithOnConflict("recents", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.delete(
            "recents",
            "(package_name, activity) NOT IN " +
                "(SELECT package_name, activity FROM recents ORDER BY at DESC LIMIT ?)",
            arrayOf(limit.toString()),
        )
    }

    fun recents(limit: Int): List<HistoryEntry> =
        readableDatabase
            .query(
                "recents",
                null,
                null,
                null,
                null,
                null,
                "at DESC",
                limit.toString(),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            HistoryEntry(
                                packageName =
                                    cursor.getString(
                                        cursor.getColumnIndexOrThrow("package_name"),
                                    ),
                                activity =
                                    cursor.getString(
                                        cursor.getColumnIndexOrThrow("activity"),
                                    ),
                                label =
                                    cursor.getString(
                                        cursor.getColumnIndexOrThrow("label"),
                                    ),
                                at = cursor.getLong(cursor.getColumnIndexOrThrow("at")),
                                count = cursor.getLong(cursor.getColumnIndexOrThrow("count")),
                            ),
                        )
                    }
                }
            }

    fun clearRecents() {
        writableDatabase.delete("recents", null, null)
    }

    fun setFavourite(
        packageName: String,
        activity: String,
        label: String,
        favourite: Boolean,
        at: Long,
        limit: Int,
    ) {
        val db = writableDatabase
        if (!favourite) {
            db.delete(
                "favourites",
                "package_name = ? AND activity = ?",
                arrayOf(packageName, activity),
            )

            return
        }

        val values =
            ContentValues().apply {
                put("package_name", packageName)
                put("activity", activity)
                put("label", label)
                put("at", at)
            }
        db.insertWithOnConflict("favourites", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.delete(
            "favourites",
            "(package_name, activity) NOT IN " +
                "(SELECT package_name, activity FROM favourites ORDER BY at DESC LIMIT ?)",
            arrayOf(limit.toString()),
        )
    }

    fun favourites(limit: Int): List<HistoryEntry> =
        readableDatabase
            .query(
                "favourites",
                null,
                null,
                null,
                null,
                null,
                "at DESC",
                limit.toString(),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            HistoryEntry(
                                packageName =
                                    cursor.getString(
                                        cursor.getColumnIndexOrThrow("package_name"),
                                    ),
                                activity =
                                    cursor.getString(
                                        cursor.getColumnIndexOrThrow("activity"),
                                    ),
                                label =
                                    cursor.getString(
                                        cursor.getColumnIndexOrThrow("label"),
                                    ),
                                at = cursor.getLong(cursor.getColumnIndexOrThrow("at")),
                            ),
                        )
                    }
                }
            }

    // ---- meta -------------------------------------------------------------

    private fun readMeta(key: String): String? =
        readableDatabase
            .query("meta", arrayOf("value"), "key = ?", arrayOf(key), null, null, null)
            .use { if (it.moveToFirst()) it.getString(0) else null }

    private fun writeMeta(
        key: String,
        value: String,
    ) {
        writableDatabase.insertWithOnConflict(
            "meta",
            null,
            ContentValues().apply {
                put("key", key)
                put("value", value)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    private fun android.database.Cursor.toIndexedPackage(): IndexedPackage =
        IndexedPackage(
            packageName = getString(getColumnIndexOrThrow("package_name")),
            label = getString(getColumnIndexOrThrow("label")),
            versionCode = getLong(getColumnIndexOrThrow("version_code")),
            enabled = getInt(getColumnIndexOrThrow("enabled")) != 0,
            system = getInt(getColumnIndexOrThrow("system")) != 0,
            iconHash =
                getColumnIndexOrThrow("icon_hash").let { index ->
                    if (isNull(index)) null else getString(index)
                },
            addedAt = getLong(getColumnIndexOrThrow("added_at")),
            removedAt =
                getColumnIndexOrThrow("removed_at").let { index ->
                    if (isNull(index)) null else getLong(index)
                },
            revision = getLong(getColumnIndexOrThrow("revision")),
        )

    private companion object {
        const val DATABASE_NAME = "launcher-index.db"
        const val VERSION = 1
        const val META_REVISION = "revision"
        const val META_INVENTORY_ID = "inventoryId"
    }
}
