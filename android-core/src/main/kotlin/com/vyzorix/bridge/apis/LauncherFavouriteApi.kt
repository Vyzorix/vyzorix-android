package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.LauncherHistory
import com.vyzorix.launcher.LauncherInventory
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pin or unpin one component.
 *
 * The write is bounded at [LauncherHistory.MAX_FAVOURITES]; pinning beyond it evicts
 * the oldest, which is the same rule the recents list uses.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LauncherFavouriteApi : ApiHandler {
    const val NAME = "launcher_favourite"

    override fun handle(call: ApiCall): ApiOutcome {
        val packageName = call.args["package"]?.trim().orEmpty()
        if (packageName.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        val favourite =
            call.args["favourite"]?.trim()?.let {
                it.toBooleanStrictOrNull()
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "favourite must be true or false",
                    )
            } ?: true

        val pm = call.context.packageManager
        val label =
            runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }
                .getOrElse {
                    return ApiOutcome.fail(
                        LauncherIconApi.NO_SUCH_PACKAGE,
                        "no package named $packageName",
                    )
                }

        val activity =
            call.args["activity"]
                ?.trim()
                .orEmpty()
                .ifEmpty { null }
        val inventory = LauncherInventory.forContext(call.context)
        LauncherHistory.setFavourite(
            inventory = inventory,
            packageName = packageName,
            activity = activity,
            label = label,
            favourite = favourite,
            at = System.currentTimeMillis(),
        )

        val entries = JSONArray()
        for (entry in LauncherHistory.favourites(inventory)) entries.put(entry.toJson())

        return ApiOutcome.ok(
            JSONObject()
                .put("package", packageName)
                .apply { activity?.let { put("activity", it) } }
                .put("favourite", favourite)
                .put("label", label)
                .put("entries", entries)
                .put("count", entries.length()),
        )
    }
}
