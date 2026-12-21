package com.vyzorix.bridge.apis

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.LocalisedLabel
import com.vyzorix.launcher.PackageQueryFlags
import com.vyzorix.screens.ScreenManager
import com.vyzorix.screens.ScreenManagerHolder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Every activity of one package, with the facts a launcher picker needs.
 *
 * `rootOnly` is the honest tier-2 limit: shell cannot start a non-exported
 * activity (`canAccessUnexportedComponents` is true only for root and system), so
 * the UI must say so rather than offering a button that fails.
 *
 * Disabled activities are included, as Activity Launcher includes them, because
 * "it is there but turned off" is the answer to most "why will this not start"
 * questions. `private` is Activity Launcher's heuristic: a component that is not
 * exported, is disabled, or is disabled until used is not meant to be opened by
 * another app. `hidePrivate` (default true) filters those out; `includePrivate`
 * overrides it for one call.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object AppActivitiesApi : ApiHandler {
    const val NAME = "app_activities"

    override fun handle(call: ApiCall): ApiOutcome {
        val packageName = call.args["package"]?.trim().orEmpty()
        if (packageName.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        val includeDisabled = booleanArg(call.args["includeDisabled"], default = true)
        val hidePrivate = booleanArg(call.args["hidePrivate"], default = true)
        val includePrivate = call.args["includePrivate"]?.let { booleanArg(it, default = false) }
        val locale = call.args["locale"]?.trim()?.takeIf { it.isNotEmpty() }

        val pm = call.context.packageManager
        val info =
            try {
                pm.getPackageInfo(packageName, PackageQueryFlags.activities(includeDisabled))
            } catch (e: PackageManager.NameNotFoundException) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "no package named $packageName",
                )
            }

        val tier = ScreenManagerHolder.forContext(call.context).tier()
        val launcher = launcherNames(pm, packageName)
        val showPrivate = includePrivate ?: !hidePrivate

        val activities = JSONArray()
        var privateCount = 0
        for (activity in info.activities.orEmpty().sortedBy { it.name }) {
            val isPrivate = activity.isPrivate(pm)
            if (isPrivate) privateCount += 1
            if (isPrivate && !showPrivate) continue

            val label = activity.loadLabel(pm).toString()
            activities.put(
                JSONObject()
                    .put("name", activity.name)
                    .put("label", label)
                    .put(
                        "labelLocalised",
                        LocalisedLabel.resolve(pm, packageName, activity.labelRes, locale) ?: label,
                    ).put("exported", activity.exported)
                    .put("enabled", activity.enabled)
                    .put("launcher", activity.name in launcher)
                    .put("main", activity.name in launcher)
                    .put("private", isPrivate)
                    .put("launchMode", launchModeName(activity.launchMode))
                    .put("taskAffinity", activity.taskAffinity.orEmpty())
                    .put("permission", activity.permission.orEmpty())
                    .put("processName", activity.processName.orEmpty())
                    .put("allowEmbedded", allowEmbedded(activity))
                    .put("rootOnly", !activity.exported)
                    .put(
                        "launchable",
                        activity.enabled &&
                            (tier >= ScreenManager.TIER_ROOTED || activity.exported),
                    ),
            )
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("package", packageName)
                .put("activities", activities)
                .put("count", activities.length())
                .put("privateHidden", if (showPrivate) 0 else privateCount)
                .put("tier", tier)
                .put("locale", locale ?: JSONObject.NULL),
        )
    }

    private fun launcherNames(
        pm: PackageManager,
        packageName: String,
    ): Set<String> {
        val intent =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)

        return pm
            .queryIntentActivities(intent, PackageQueryFlags.packages(true))
            .mapNotNull { it.activityInfo?.name }
            .toSet()
    }

    /**
     * Activity Launcher's "private" rule, restated for a remote caller.
     *
     * Android has no public `ActivityInfo.isPrivate`; the honest definition is the
     * one the platform acts on — not exported, or not enabled, or disabled until
     * used. The enabled-state check is the explicit override a user or a package can
     * set, which `isEnabled` alone does not see.
     */
    private fun ActivityInfo.isPrivate(pm: PackageManager): Boolean {
        if (!exported) return true

        return when (
            pm.getComponentEnabledSetting(
                android.content.ComponentName(packageName, name),
            )
        ) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> false
            else -> !isEnabled
        }
    }

    private fun launchModeName(mode: Int): String =
        when (mode) {
            ActivityInfo.LAUNCH_MULTIPLE -> "standard"
            ActivityInfo.LAUNCH_SINGLE_TOP -> "singleTop"
            ActivityInfo.LAUNCH_SINGLE_TASK -> "singleTask"
            ActivityInfo.LAUNCH_SINGLE_INSTANCE -> "singleInstance"
            4 -> "singleInstancePerTask"
            else -> "unknown"
        }

    /**
     * `android:allowEmbedded="true"`.
     *
     * `FLAG_ALLOW_EMBEDDED` (0x80000000) is `@hide`; the public API exposes the
     * newer `FLAG_ALLOW_UNTRUSTED_ACTIVITY_EMBEDDING` (API 31). Both are checked by
     * their literal values so the app compiles against the SDK stubs and still reads
     * the old flag on devices that only set it.
     */
    private fun allowEmbedded(activity: ActivityInfo): Boolean =
        activity.flags and 0x10000000 != 0 || activity.flags and 0x80000000.toInt() != 0
}
