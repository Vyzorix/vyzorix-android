package com.vyzorix.bridge.apis

import android.content.ComponentName
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.LauncherHistory
import com.vyzorix.launcher.LauncherInventory
import com.vyzorix.screens.ScreenErrors
import com.vyzorix.screens.ScreenException
import com.vyzorix.screens.ScreenManager
import org.json.JSONObject

/**
 * Launches a package into an existing virtual screen.
 *
 * The screen must already exist; the display is the helper's, and the app can only
 * ask the helper to start an activity on it. Tier 2 cannot start a non-exported
 * activity, so that refusal is stated here rather than left to `am`.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
class AppLaunchDisplayApi(
    private val manager: ScreenManager,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val screenId = call.args["screenId"]?.trim().orEmpty()
        if (screenId.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "screenId is required")
        }
        val packageName = call.args["package"]?.trim().orEmpty()
        if (packageName.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        manager.get(screenId)
            ?: return ApiOutcome.fail(ScreenErrors.NO_SUCH_SCREEN, "no screen $screenId")

        val intent =
            when (val parsed = LaunchArgs.parse(call.args)) {
                is ParsedLaunch.Ok -> parsed.intent
                is ParsedLaunch.Invalid -> return ApiOutcome.fail(parsed.code, parsed.detail)
            }

        val explicit = call.args["activity"]?.trim().orEmpty()
        val component =
            launchComponent(call.context, packageName, explicit)
                ?: return ApiOutcome.fail(
                    ScreenErrors.NO_LAUNCHER_ACTIVITY,
                    "$packageName has no launcher activity",
                )

        val exported =
            runCatching {
                call.context.packageManager
                    .getActivityInfo(ComponentName(packageName, component.substringAfter('/')), 0)
                    .exported
            }.getOrDefault(false)
        if (!exported && manager.tier() < ScreenManager.TIER_ROOTED) {
            return ApiOutcome.fail(
                ScreenErrors.NOT_EXPORTED,
                "this activity is not exported; launching it needs root",
            )
        }

        val forceStop = booleanArg(call.args["forceStop"], default = false)

        return try {
            val updated = manager.launchOnDisplay(screenId, component, forceStop, intent)
            val label =
                runCatching {
                    call.context.packageManager
                        .getApplicationLabel(
                            call.context.packageManager.getApplicationInfo(packageName, 0),
                        ).toString()
                }.getOrDefault(packageName)
            LauncherHistory.record(
                inventory = LauncherInventory.forContext(call.context),
                packageName = packageName,
                activity = component.substringAfter('/'),
                label = label,
                at = System.currentTimeMillis(),
            )

            ApiOutcome.ok(
                JSONObject()
                    .put("result", "started")
                    .put("package", packageName)
                    .put("activity", component.substringAfter('/'))
                    .put("tier", manager.tier())
                    .put("screenId", screenId)
                    .put("displayId", updated.displayId)
                    .put("intent", intent.toJson())
                    .put("detail", ""),
            )
        } catch (e: ScreenException) {
            ApiOutcome.fail(e.code, e.message)
        }
    }

    companion object {
        const val NAME = "app_launch_display"
    }
}
