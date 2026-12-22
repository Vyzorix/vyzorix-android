package com.vyzorix.bridge.apis

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * Every package on the device, including the ones the package database hides.
 *
 * Three filters stand between a caller and a full list, and this API lifts all
 * three:
 *
 *  - **Hidden packages.** A device owner can hide a package with
 *    `DevicePolicyManager.setApplicationHidden`, which sets a per-user `hidden`
 *    flag; the listing drops it unless `MATCH_UNINSTALLED_PACKAGES` is passed. That
 *    flag is passed here.
 *  - **Package visibility.** Android 11+ filters listings by what the caller may
 *    see; `QUERY_ALL_PACKAGES` lifts it, and the app declares it.
 *  - **Whatever the database still refuses to name.** Every APK on the system
 *    partitions is readable, so the filesystem is swept as well
 *    ([PackageArchiveScan]) and a package found there but absent from the listing is
 *    reported with `source="archive"` and `hidden=true`. This is the route that works
 *    for a package hidden by policy, kept after uninstall, or otherwise left out of
 *    the listing: no flag reaches it, a directory listing does.
 *
 * `count`, `countFromPackageManager` and `countHidden` are reported together so a
 * partial answer is never mistaken for the whole device. No runtime permission.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PUBLIC,
    ],
)
object InstalledAppsApi : ApiHandler {

    const val NAME = "installed_apps"

    override fun handle(call: ApiCall): ApiOutcome {
        val pm = call.context.packageManager
        // `booleanArg`, not `toBooleanStrictOrNull`: a console sends `0` as readily as
        // `false`, and the strict parse turns `includeArchive=0` into the default (true).
        val includeArchive = booleanArg(call.args["includeArchive"], default = true)

        // A listing that threw is not the same as a listing that was empty: every package
        // the archive sweep finds would otherwise be reported as hidden by policy.
        val listing = runCatching { pm.getInstalledPackages(wideFlags()) }
        val listed = listing.getOrDefault(emptyList())
        val onDisk = if (includeArchive) PackageArchiveScan.scan(pm) else emptyMap()
        val known = listed.map { it.packageName }.toHashSet()

        val array = JSONArray()
        for (info in listed.sortedBy { it.packageName }) {
            val flags = info.applicationInfo?.flags ?: 0

            array.put(
                JSONObject()
                    .put("packageName", info.packageName)
                    .put("versionName", info.versionName.orEmpty())
                    .put("versionCode", versionCodeOf(info))
                    .put("system", flags and ApplicationInfo.FLAG_SYSTEM != 0)
                    .put("enabled", info.applicationInfo?.enabled ?: false)
                    .put("source", "package_manager")
                    .put("hidden", false)
                    .put("apkPath", info.applicationInfo?.sourceDir ?: JSONObject.NULL),
            )
        }

        // Packages the database did not name, in a stable order so two dumps of the
        // same device can be compared.
        for (archive in onDisk.values.sortedBy { it.packageName }) {
            if (archive.packageName in known) continue

            array.put(
                JSONObject()
                    .put("packageName", archive.packageName)
                    .put("versionName", archive.versionName)
                    .put("versionCode", archive.versionCode)
                    .put("system", archive.system)
                    .put("enabled", true)
                    .put("source", "archive")
                    .put("hidden", true)
                    .put("apkPath", archive.apkPath),
            )
        }

        val hidden = if (listing.isSuccess) onDisk.keys.count { it !in known } else 0

        return ApiOutcome.ok(
            JSONObject()
                .put("packages", array)
                .put("count", array.length())
                .put("countFromPackageManager", listed.size)
                .put("countHidden", hidden)
                .put(
                    "packageManagerError",
                    listing.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                        ?: JSONObject.NULL,
                ).put("ownPackage", call.context.packageName),
        )
    }

    /**
     * The broadest listing this build supports.
     *
     * `MATCH_UNINSTALLED_PACKAGES` is the one that matters for a hidden package: it is
     * the flag `PackageUserState.isAvailable()` consults. `MATCH_DISABLED_COMPONENTS`
     * brings in the components of a disabled package, and `MATCH_APEX` covers APEX
     * modules. `MATCH_FACTORY_ONLY` would add factory-only images but is not public
     * API, so it is left out; the archive sweep covers what it would have added.
     */
    private fun wideFlags(): Int {
        var flags =
            PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            flags = flags or PackageManager.MATCH_APEX
        }

        return flags
    }

/**
     * The package's version code as a Long.
     *
     * `PackageInfo.longVersionCode` is API 28 and `minSdk` is 26, so calling it
     * unguarded is a `NoSuchMethodError` on a 26 or 27 device — found by the smoke test,
     * which is exactly the class of bug it exists for. `versionCode` is an Int and
     * available from API 1, so it is the fallback; a version code above Int.MAX_VALUE is
     * theoretical for a sideloaded app and would be truncated rather than crash.
     */
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
}
