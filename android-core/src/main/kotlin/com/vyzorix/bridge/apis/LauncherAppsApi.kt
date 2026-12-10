package com.vyzorix.bridge.apis

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.screens.ScreenManager
import com.vyzorix.screens.ScreenManagerHolder
import org.json.JSONArray
import org.json.JSONObject

/**
 * The packages a launcher surface needs, and nothing else.
 *
 * Deliberately not `packages_dump`: that API parses every component of every
 * package and OOM-killed a 1.8 GB device. This one is bounded, paged, and asks
 * for activities only when the caller opts in.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LauncherAppsApi : ApiHandler {
    const val NAME = "launcher_apps"

    private const val DEFAULT_LIMIT = 200

    override fun handle(call: ApiCall): ApiOutcome {
        val context = call.context
        val pm = context.packageManager
        val tier = ScreenManagerHolder.forContext(context).tier()

        val filter = call.args["filter"]?.trim()?.lowercase() ?: "all"
        if (filter !in setOf("all", "user", "system")) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "filter must be all, user or system",
            )
        }
        val query =
            call.args["query"]
                ?.trim()
                ?.lowercase()
                .orEmpty()
        val limit = call.args["limit"]?.toIntOrNull() ?: DEFAULT_LIMIT
        val offset = (call.args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val components = call.args["components"]?.toBooleanStrictOrNull() ?: false

        val all =
            pm
                .getInstalledPackages(if (components) PackageManager.GET_ACTIVITIES else 0)
                .mapNotNull { info -> info.applicationInfo?.let { info to it } }
                .filter { (_, app) ->
                    when (filter) {
                        "user" -> app.flags and ApplicationInfo.FLAG_SYSTEM == 0
                        "system" -> app.flags and ApplicationInfo.FLAG_SYSTEM != 0
                        else -> true
                    }
                }.sortedWith(
                    compareBy(
                        {
                            it.second
                                .loadLabel(pm)
                                .toString()
                                .lowercase()
                        },
                        { it.first.packageName },
                    ),
                )

        val matched =
            if (query.isEmpty()) {
                all
            } else {
                all.filter { (info, app) ->
                    info.packageName.lowercase().contains(query) ||
                        app
                            .loadLabel(pm)
                            .toString()
                            .lowercase()
                            .contains(query)
                }
            }

        val page = matched.drop(offset).let { if (limit > 0) it.take(limit) else it }

        val packages = JSONArray()
        for ((info, app) in page) {
            packages.put(
                JSONObject()
                    .put("packageName", info.packageName)
                    .put("label", app.loadLabel(pm).toString())
                    .put("versionName", info.versionName.orEmpty())
                    .put("versionCode", versionCodeOf(info))
                    .put("uid", app.uid)
                    .put("system", app.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                    .put("enabled", app.enabled)
                    .put("sourceDir", app.sourceDir.orEmpty())
                    .put("splitSourceDirs", JSONArray(app.splitSourceDirs?.toList().orEmpty()))
                    .put("iconAvailable", app.icon != 0)
                    .put("launchable", launchable(pm, info.packageName, tier))
                    .put("launcherActivity", launcherActivity(pm, info.packageName))
                    .apply { if (components) put("activityCount", info.activities?.size ?: 0) },
            )
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("packages", packages)
                .put("count", packages.length())
                .put("totalAvailable", matched.size)
                .put("truncated", page.size < matched.size)
                .put("ownPackage", context.packageName)
                .put("tier", tier)
                .put("componentsLoaded", components),
        )
    }

    private fun launcherActivity(
        pm: PackageManager,
        packageName: String,
    ): String =
        runCatching {
            pm.getLaunchIntentForPackage(packageName)?.component?.className
        }.getOrNull().orEmpty()

    private fun launchable(
        pm: PackageManager,
        packageName: String,
        tier: Int,
    ): Boolean {
        val intent =
            runCatching { pm.getLaunchIntentForPackage(packageName) }.getOrNull() ?: return false
        val component = intent.component ?: return false
        val exported = runCatching { pm.getActivityInfo(component, 0).exported }.getOrDefault(true)

        return tier >= ScreenManager.TIER_ROOTED || exported
    }

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
}
