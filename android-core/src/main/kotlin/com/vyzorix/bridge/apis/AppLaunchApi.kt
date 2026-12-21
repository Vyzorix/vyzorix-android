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
import com.vyzorix.launcher.LauncherHistory
import com.vyzorix.launcher.LauncherInventory
import com.vyzorix.screens.LaunchIntent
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
 *
 * The optional intent arguments (action, categories, data, typed extras, flags)
 * extend this command rather than adding another: they are what turns "open the
 * launcher activity" into "open this deep link". They require a component, because
 * this surface launches components and does not broadcast into the system.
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
        val intent =
            when (val parsed = LaunchArgs.parse(call.args)) {
                is ParsedLaunch.Ok -> parsed.intent
                is ParsedLaunch.Invalid -> return ApiOutcome.fail(parsed.code, parsed.detail)
            }

        if (packageName.isEmpty()) {
            if (!intent.isEmpty) {
                val refusal = LaunchArgs.implicitRefusal()

                return ApiOutcome.fail(refusal.code, refusal.detail)
            }

            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        val context = call.context
        val pm = context.packageManager
        val manager = ScreenManagerHolder.forContext(context)
        val tier = manager.tier()
        val forceStop = booleanArg(call.args["forceStop"], default = false)
        val explicit = call.args["activity"]?.trim().orEmpty()

        val component =
            launchComponent(context, packageName, explicit)
                ?: return ApiOutcome.fail(
                    ScreenErrors.NO_LAUNCHER_ACTIVITY,
                    "$packageName has no launcher activity",
                )

        if (tier >= ScreenManager.TIER_SHELL) {
            return try {
                manager.launchPrimary(component, forceStop, intent)
                rememberLaunch(context, packageName, component)

                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "started")
                        .put("package", packageName)
                        .put("activity", component.substringAfter('/'))
                        .put("tier", tier)
                        .put("displayId", 0)
                        .put("notificationId", JSONObject.NULL)
                        .put("intent", intent.toJson())
                        .put("detail", ""),
                )
            } catch (e: ScreenException) {
                ApiOutcome.fail(e.code, e.message)
            }
        }

        val notificationIntent =
            Intent()
                .setClassName(packageName, component.substringAfter('/'))
                .apply { intent.applyTo(this) }
        val label = appLabel(pm, packageName)
        val notificationId =
            LaunchNotification.post(
                context,
                notificationIntent,
                packageName,
                label,
            )
        rememberLaunch(context, packageName, component)

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "pending_user")
                .put("package", packageName)
                .put("activity", component.substringAfter('/'))
                .put("tier", tier)
                .put("displayId", 0)
                .put("notificationId", notificationId)
                .put("intent", intent.toJson())
                .put("detail", "tap the notification on the device to open it"),
        )
    }

    private fun rememberLaunch(
        context: Context,
        packageName: String,
        component: String,
    ) {
        val label = appLabel(context.packageManager, packageName)
        LauncherHistory.record(
            inventory = LauncherInventory.forContext(context),
            packageName = packageName,
            activity = component.substringAfter('/'),
            label = label,
            at = System.currentTimeMillis(),
        )
    }

    private fun appLabel(
        pm: PackageManager,
        packageName: String,
    ): String =
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }
            .getOrDefault(packageName)
}

/** The intent arguments as they appear in a response, for a console to echo back. */
internal fun LaunchIntent.toJson(): JSONObject =
    JSONObject()
        .put("action", action ?: JSONObject.NULL)
        .put("categories", org.json.JSONArray(categories))
        .put("data", data ?: JSONObject.NULL)
        .put("flags", flags)
        .put(
            "extras",
            JSONObject().apply {
                for (extra in extras) {
                    put(
                        extra.key,
                        JSONObject().put("type", extra.type.wire).put("value", extra.value),
                    )
                }
            },
        )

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
