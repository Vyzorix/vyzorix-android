package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.screens.ScreenErrors
import com.vyzorix.screens.ScreenException
import com.vyzorix.screens.ScreenManager
import org.json.JSONObject

/**
 * Creates a screen and launches a package into it.
 *
 * The interactive console uses the local WS (`screens_open`); this API is for
 * automation and the CLI, and it is the same state machine underneath.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
class ScreenCreateApi(
    private val manager: ScreenManager,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val packageName = call.args["package"]?.trim().orEmpty()
        if (packageName.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        val screenId =
            call.args["screenId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: "s" + (System.currentTimeMillis() % 100_000)
        val width = call.args["width"]?.toIntOrNull() ?: ScreenManager.DEFAULT_WIDTH
        val height = call.args["height"]?.toIntOrNull() ?: ScreenManager.DEFAULT_HEIGHT
        val dpi = call.args["dpi"]?.toIntOrNull() ?: ScreenManager.DEFAULT_DPI
        val codec = call.args["codec"]?.trim()?.lowercase() ?: ScreenManager.CODEC_H264
        if (codec !in setOf(ScreenManager.CODEC_H264, ScreenManager.CODEC_JPEG)) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "codec must be h264 or jpeg")
        }

        val component =
            launchComponent(call.context, packageName, call.args["activity"]?.trim().orEmpty())
                ?: return ApiOutcome.fail(
                    ScreenErrors.NO_LAUNCHER_ACTIVITY,
                    "$packageName has no launcher activity",
                )

        return try {
            val screen = manager.create(screenId, packageName, component, width, height, dpi, codec)
            ApiOutcome.ok(
                ScreenListApi.json(screen).put(
                    "stream",
                    JSONObject()
                        .put("transport", "local-ws")
                        .put("surface", "screens")
                        .put("screenId", screenId),
                ),
            )
        } catch (e: ScreenException) {
            ApiOutcome.fail(e.code, e.message)
        }
    }

    companion object {
        const val NAME = "screen_create"
    }
}
