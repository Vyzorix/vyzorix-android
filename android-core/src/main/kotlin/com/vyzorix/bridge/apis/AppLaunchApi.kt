package com.vyzorix.bridge.apis

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.screens.LaunchNotification
import com.vyzorix.screens.ScreenErrors
import com.vyzorix.screens.ScreenException
import com.vyzorix.screens.ScreenManager
import com.vyzorix.screens.ScreenManagerHolder
import org.json.JSONObject

/**
 * Launches a package on the **primary** display.
 *
 * At tier 2/3 the shell starts it (`am start-activity`). At tier 1 the agent is
 * headless, so a direct start is a background activity start the OS drops; the
 * launch is a notification the user taps, and the answer is `pending_user` rather
 * than a false `started`.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object AppLaunchApi : ApiHandler {
    const val NAME = "app_launch"

    override fun handle(call: ApiCall): ApiOutcome {
        val packageName = call.args["package"]?.trim().orEmpty()
        if (packageName.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        val context = call.context
        val pm = context.packageManager
        val manager = ScreenManagerHolder.forContext(context)
        val tier = manager.tier()
        val forceStop = call.args["forceStop"]?.toBooleanStrictOrNull() ?: false
        val explicit = call.args["activity"]?.trim().orEmpty()

        val component =
            launchComponent(context, packageName, explicit)
                ?: return ApiOutcome.fail(
                    ScreenErrors.NO_LAUNCHER_ACTIVITY,
                    "$packageName has no launcher activity",
                )

        if (tier >= ScreenManager.TIER_SHELL) {
            return try {
                manager.launchPrimary(component, forceStop)
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "started")
                        .put("package", packageName)
                        .put("activity", component.substringAfter('/'))
                        .put("tier", tier)
                        .put("displayId", 0)
                        .put("notificationId", JSONObject.NULL)
                        .put("detail", ""),
                )
            } catch (e: ScreenException) {
                ApiOutcome.fail(e.code, e.message)
            }
        }

        val intent =
            if (explicit.isEmpty()) {
                pm.getLaunchIntentForPackage(packageName)
                    ?: return ApiOutcome.fail(
                        ScreenErrors.NO_LAUNCHER_ACTIVITY,
                        "$packageName has no launcher activity",
                    )
            } else {
                Intent().setClassName(packageName, component.substringAfter('/'))
            }
        val label = appLabel(pm, packageName)
        val notificationId = LaunchNotification.post(context, intent, packageName, label)

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "pending_user")
                .put("package", packageName)
                .put("activity", component.substringAfter('/'))
                .put("tier", tier)
                .put("displayId", 0)
                .put("notificationId", notificationId)
                .put("detail", "tap the notification on the device to open it"),
        )
    }

    private fun appLabel(
        pm: PackageManager,
        packageName: String,
    ): String =
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }
            .getOrDefault(packageName)
}

/**
 * The `pkg/class` component for a launch, or null when the package has no launcher
 * activity and none was named.
 */
internal fun launchComponent(
    context: Context,
    packageName: String,
    explicitActivity: String,
): String? {
    if (explicitActivity.isNotEmpty()) {
        return normalizeComponent(packageName, explicitActivity)
    }

    val intent =
        runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull()

    return intent?.component?.let { "${it.packageName}/${it.className}" }
}

/** Accepts `.Main`, `Main`, `pkg/.Main` and `pkg/pkg.Main`. */
internal fun normalizeComponent(
    packageName: String,
    activity: String,
): String =
    when {
        activity.startsWith(".") -> "$packageName/$packageName$activity"
        activity.contains('/') -> {
            val pkg = activity.substringBefore('/')
            val cls = activity.substringAfter('/')
            if (cls.startsWith(".")) "$pkg/$pkg$cls" else "$pkg/$cls"
        }
        else -> "$packageName/$activity"
    }
