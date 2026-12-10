package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.screens.ScreenManager
import org.json.JSONObject

/** Destroys one screen. Idempotent. */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
class ScreenDestroyApi(
    private val manager: ScreenManager,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val screenId = call.args["screenId"]?.trim().orEmpty()
        if (screenId.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "screenId is required")
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("screenId", screenId)
                .put("destroyed", manager.destroy(screenId)),
        )
    }

    companion object {
        const val NAME = "screen_destroy"
    }
}
