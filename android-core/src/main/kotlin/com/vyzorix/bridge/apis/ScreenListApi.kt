package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.screens.Screen
import com.vyzorix.screens.ScreenManager
import org.json.JSONArray
import org.json.JSONObject

/** The live screens, for the console's status and the CLI. */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
class ScreenListApi(
    private val manager: ScreenManager,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val screens = JSONArray()
        for (screen in manager.list()) {
            screens.put(json(screen))
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("screens", screens)
                .put("count", screens.length())
                .put("max", manager.maxScreens())
                .put("tier", manager.tier()),
        )
    }

    companion object {
        const val NAME = "screen_list"

        internal fun json(screen: Screen): JSONObject =
            JSONObject()
                .put("screenId", screen.screenId)
                .put("displayId", screen.displayId)
                .put("width", screen.width)
                .put("height", screen.height)
                .put("dpi", screen.dpi)
                .put("tier", screen.tier)
                .put("mechanism", screen.mechanism)
                .put("package", screen.packageName)
                .put("activity", screen.activity.substringAfter('/'))
                .put("state", screen.state.wire)
                .put("createdAt", screen.createdAt)
                .put("codec", screen.codec)
    }
}
