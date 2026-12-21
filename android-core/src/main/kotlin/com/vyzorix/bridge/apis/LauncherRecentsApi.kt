package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.HistoryEntry
import com.vyzorix.launcher.LauncherHistory
import com.vyzorix.launcher.LauncherInventory
import org.json.JSONArray
import org.json.JSONObject

/** One recents/favourites row on the wire. */
internal fun HistoryEntry.toJson(): JSONObject =
    JSONObject()
        .put("package", packageName)
        .apply { if (!activity.isNullOrEmpty()) put("activity", activity) }
        .put("label", label)
        .put("at", at)
        .put("count", count)

/**
 * What this device launched, newest first.
 *
 * A device fact, not a browser fact: it follows the user between browsers. The
 * list is bounded and one row per component, so `count` says how often a component
 * was opened rather than growing the list.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LauncherRecentsApi : ApiHandler {
    const val NAME = "launcher_recents"

    override fun handle(call: ApiCall): ApiOutcome {
        val inventory = LauncherInventory.forContext(call.context)
        val clear = booleanArg(call.args["clear"], default = false)
        if (clear) LauncherHistory.clearRecents(inventory)

        val entries = if (clear) emptyList() else LauncherHistory.recents(inventory)
        val array = JSONArray()
        for (entry in entries) array.put(entry.toJson())

        return ApiOutcome.ok(
            JSONObject()
                .put("entries", array)
                .put("count", array.length())
                .put("limit", LauncherHistory.MAX_RECENTS)
                .put("cleared", clear),
        )
    }
}
