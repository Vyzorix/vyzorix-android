package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.IndexedPackage
import com.vyzorix.launcher.LauncherInventory
import org.json.JSONArray
import org.json.JSONObject

/**
 * The cached package inventory, as a snapshot or a delta.
 *
 * `since` is the opaque cursor the last answer returned; without it the caller gets
 * a full snapshot. With it, only what was added, changed or removed since — which is
 * what lets the console search locally instead of re-enumerating every package on
 * every keystroke.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LauncherInventoryApi : ApiHandler {
    const val NAME = "launcher_inventory"

    override fun handle(call: ApiCall): ApiOutcome {
        val sinceArg = call.args["since"]?.trim().orEmpty()
        val since =
            if (sinceArg.isEmpty()) {
                null
            } else {
                sinceArg.toLongOrNull()
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "since must be a cursor returned by this API",
                    )
            }

        val inventory = LauncherInventory.forContext(call.context)
        inventory.ensureWatching()
        val snapshot = inventory.snapshot(since)

        val packages = JSONArray()
        for (entry in snapshot.packages) {
            packages.put(entry.toJson())
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("inventoryId", snapshot.inventoryId)
                .put("syncedAt", snapshot.syncedAt)
                .put("count", snapshot.count)
                .put("packages", packages)
                .put("removed", JSONArray(snapshot.removed))
                .put("cursor", snapshot.cursor)
                .put("since", since?.toString() ?: JSONObject.NULL)
                .put("full", since == null),
        )
    }

    private fun IndexedPackage.toJson(): JSONObject =
        JSONObject()
            .put("packageName", packageName)
            .put("label", label)
            .put("versionCode", versionCode)
            .put("enabled", enabled)
            .put("system", system)
            .put("iconHash", iconHash ?: JSONObject.NULL)
            .put("addedAt", addedAt)
            .apply { removedAt?.let { put("removedAt", it) } }
}
