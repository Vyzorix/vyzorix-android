package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.screens.ScreenException
import com.vyzorix.screens.ScreenManager
import org.json.JSONObject

/**
 * Injects one input event into a screen.
 *
 * The interactive console uses the WS `Input` frame instead; this is for
 * automation and the CLI, where a request/response round trip per gesture is
 * acceptable.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
class ScreenInputApi(
    private val manager: ScreenManager,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val screenId = call.args["screenId"]?.trim().orEmpty()
        if (screenId.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "screenId is required")
        }
        val action =
            call.args["action"]
                ?.trim()
                ?.lowercase()
                .orEmpty()
        if (action.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "action is required")
        }

        return try {
            manager.input(
                screenId = screenId,
                action = action,
                x = call.args["x"]?.toDoubleOrNull() ?: 0.0,
                y = call.args["y"]?.toDoubleOrNull() ?: 0.0,
                x2 = call.args["x2"]?.toDoubleOrNull() ?: 0.0,
                y2 = call.args["y2"]?.toDoubleOrNull() ?: 0.0,
                durationMs = call.args["durationMs"]?.toIntOrNull() ?: 300,
                keycode = call.args["keycode"]?.toIntOrNull() ?: 0,
                text = call.args["text"].orEmpty(),
            )
            ApiOutcome.ok(JSONObject().put("screenId", screenId).put("injected", true))
        } catch (e: ScreenException) {
            ApiOutcome.fail(e.code, e.message)
        }
    }

    companion object {
        const val NAME = "screen_input"
    }
}
