package com.vyzorix.bridge.apis

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * Takes the person to the one Settings screen that grants what is missing.
 *
 * `action=list` is the checklist: every grant, its current state and the screen that
 * changes it. `action=check` re-reads one. `action=open` deep-links to it — one grant per
 * call, because a batch would walk the user through a maze and each step needs its own
 * verification.
 *
 * It never grants anything itself (no app can) and it does not report success because a
 * screen opened: the answer is the state *now*, with the instruction to re-check.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object EscalationAssistApi : ApiHandler {
    const val NAME = "escalation_assist"

    private val ACTIONS = listOf("list", "check", "open")
    private val GRANTS =
        listOf(
            "usage_access",
            "notifications",
            "all_files",
            "write_settings",
            "battery",
            "install_packages",
            "accessibility",
        )

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "list")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)
        val context = call.context

        if (action == "list") {
            val array = JSONArray()
            var missing = 0

            for (grant in GRANTS) {
                val granted = DiagnoseApi.grantState(context, grant)
                if (!granted) missing++

                array.put(
                    JSONObject()
                        .put("grant", grant)
                        .put("granted", granted)
                        .put("screen", screenName(grant)),
                )
            }

            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "list")
                    .put("grants", array)
                    .put("missing", missing),
            )
        }

        val grant = Args.text(call, "grant").lowercase()
        if (grant !in GRANTS) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "grant must be one of ${GRANTS.joinToString("|")}",
            )
        }

        if (action == "check") {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "check")
                    .put("grant", grant)
                    .put("granted", DiagnoseApi.grantState(context, grant)),
            )
        }

        val intent =
            intentFor(grant, context)
                ?: return ApiOutcome.ok(
                    JSONObject()
                        .put("result", "unsupported")
                        .put("grant", grant)
                        .put("detail", "this Android version has no screen for that grant"),
                )

        val failure =
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .exceptionOrNull()

        return ApiOutcome.ok(
            JSONObject()
                .put("result", if (failure == null) "opened" else "failed")
                .put("grant", grant)
                .put("granted", DiagnoseApi.grantState(context, grant))
                .put("screen", screenName(grant))
                .put(
                    "detail",
                    failure?.let { "${it.javaClass.simpleName}: ${it.message}" }
                        ?: "flip the switch on the device, then action=check",
                ),
        )
    }

    private fun screenName(grant: String): String =
        when (grant) {
            "usage_access" -> "Settings > Special app access > Usage access"
            "notifications" -> "Settings > Apps > Notifications"
            "all_files" -> "Settings > Special app access > All files access"
            "write_settings" -> "Settings > Apps > Modify system settings"
            "battery" -> "Settings > Apps > Battery > Unrestricted"
            "install_packages" -> "Settings > Special app access > Install unknown apps"
            else -> "Settings > Accessibility"
        }

    private fun intentFor(
        grant: String,
        context: Context,
    ): Intent? =
        when (grant) {
            "usage_access" -> packageIntent(Settings.ACTION_USAGE_ACCESS_SETTINGS, context)
            "notifications" ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            "all_files" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    packageIntent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, context)
                } else {
                    null
                }
            "write_settings" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    packageIntent(Settings.ACTION_MANAGE_WRITE_SETTINGS, context)
                } else {
                    null
                }
            "battery" ->
                packageIntent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    context,
                )
            "install_packages" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    packageIntent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, context)
                } else {
                    null
                }
            else -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }

    private fun packageIntent(
        action: String,
        context: Context,
    ): Intent = Intent(action, Uri.parse("package:${context.packageName}"))
}
