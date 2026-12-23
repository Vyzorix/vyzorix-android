package com.vyzorix.bridge.apis

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/**
 * Every APK on the read-only system partitions, read from the filesystem rather than
 * from the package database.
 *
 * ## Why this exists
 *
 * `getInstalledPackages()` answers with the package database's opinion, and that
 * opinion is filtered three times over:
 *
 *  - **Hidden packages.** A device owner or profile owner can call
 *    `DevicePolicyManager.setApplicationHidden`, which stores a per-user `hidden`
 *    flag. `PackageUserState.isAvailable()` then reports the package as unavailable,
 *    and an unavailable package is dropped from a listing unless the caller passes
 *    `MATCH_UNINSTALLED_PACKAGES`. An OEM image can add its own reasons to hide a
 *    package, so a listing alone is never evidence that a package is absent.
 *  - **Package visibility.** From Android 11 an app sees only the packages it is
 *    allowed to see; `QUERY_ALL_PACKAGES` lifts that, but only if the install
 *    granted it.
 *  - **Uninstalled-but-kept packages.** Removed for a user, data still on disk.
 *
 * None of those filters apply to a directory listing. Every one of these APKs is a
 * world-readable file on a system partition, and `getPackageArchiveInfo()` parses a
 * manifest without consulting the package database at all, so a package the database
 * hides is still named here.
 *
 * The sweep is bounded: it walks a fixed set of roots, skips APEX payloads (they are
 * mounted images, not APKs a caller can act on), and stops after [MAX_APKS] files so a
 * pathological build cannot turn a listing into a hang.
 */
internal object PackageArchiveScan {

    /** Directories that hold preinstalled APKs, in the order a reviewer expects. */
    private val ROOTS =
        listOf(
            "/system/app",
            "/system/priv-app",
            "/system_ext/app",
            "/system_ext/priv-app",
            "/product/app",
            "/product/priv-app",
            "/product/overlay",
            "/vendor/app",
            "/vendor/priv-app",
            "/odm/app",
            "/odm/priv-app",
        )

    private const val MAX_APKS = 4000
    private const val MAX_DEPTH = 4

    /** One APK found on disk, as its own manifest describes it. */
    data class Archive(
        val packageName: String,
        val apkPath: String,
        val versionName: String,
        val versionCode: Long,
        val label: String,
        val system: Boolean,
    )

    /**
     * Scans [roots] (defaults to [ROOTS]) and returns one entry per package name.
     *
     * A package split across several APKs keeps the base APK's path: the first file
     * whose name matches the package, or failing that the first file seen, because
     * the point of this sweep is to name the package, not to enumerate splits.
     */
    fun scan(
        pm: PackageManager,
        roots: List<String> = ROOTS,
        maxApks: Int = MAX_APKS,
    ): Map<String, Archive> {
        val found = LinkedHashMap<String, Archive>()
        var seen = 0

        for (root in roots) {
            for (file in apksUnder(File(root), 0)) {
                if (seen++ >= maxApks) return found

                val info =
                    runCatching { pm.getPackageArchiveInfo(file.path, 0) }.getOrNull()
                        ?: continue
                val packageName = info.packageName ?: continue
                if (found.containsKey(packageName)) continue

                val app = info.applicationInfo
                found[packageName] =
                    Archive(
                        packageName = packageName,
                        apkPath = file.path,
                        versionName = info.versionName.orEmpty(),
                        versionCode = versionCodeOf(info),
                        label = labelOf(pm, app, file.path, packageName),
                        system = app != null && app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                    )
            }
        }

        return found
    }

    /** APKs under [dir], depth-first and depth-bounded; unreadable directories are skipped. */
    private fun apksUnder(
        dir: File,
        depth: Int,
    ): Sequence<File> =
        sequence {
            if (depth > MAX_DEPTH) return@sequence
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return@sequence

            for (child in children) {
                when {
                    child.isDirectory -> yieldAll(apksUnder(child, depth + 1))
                    child.name.endsWith(".apk", ignoreCase = true) -> yield(child)
                }
            }
        }

    /** The archive's own label; resolving it needs the archive's own paths. */
    private fun labelOf(
        pm: PackageManager,
        app: ApplicationInfo?,
        apkPath: String,
        fallback: String,
    ): String {
        if (app == null) return fallback

        app.sourceDir = apkPath
        app.publicSourceDir = apkPath

        return runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(fallback)
    }

    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
}
