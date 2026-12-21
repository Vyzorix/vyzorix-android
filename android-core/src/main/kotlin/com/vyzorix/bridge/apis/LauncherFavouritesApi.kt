package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.LauncherHistory
import com.vyzorix.launcher.LauncherInventory
import org.json.JSONArray
import org.json.JSONObject

/**
 * Every pinned component, newest first.
 *
 * The console mirrors this list; with an older agent it falls back to browser-local
 * storage, so the same UI works against a smaller truth.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LauncherFavouritesApi : ApiHandler {
    const val NAME = "launcher_favourites"

    override fun handle(call: ApiCall): ApiOutcome {
        val inventory = LauncherInventory.forContext(call.context)
        val array = JSONArray()
        for (entry in LauncherHistory.favourites(inventory)) array.put(entry.toJson())

        return ApiOutcome.ok(
            JSONObject()
                .put("entries", array)
                .put("count", array.length())
                .put("limit", LauncherHistory.MAX_FAVOURITES),
        )
    }
}
