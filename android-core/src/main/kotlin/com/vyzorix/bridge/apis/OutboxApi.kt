package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import org.json.JSONObject

/**
 * The local queue of things waiting to leave the device.
 *
 * `list` is what a console polls; `stat` is the same without the per-file detail. `delete`
 * is the acknowledgement, and it takes an optional `expectedSha256` so a caller cannot
 * delete the wrong bundle when a name repeats. `prune` enforces a smaller cap than the
 * built-in one when a device is short of space.
 *
 * Nothing is removed automatically: only the caller knows it has the bytes.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object OutboxApi : ApiHandler {
    const val NAME = "outbox"

    private val ACTIONS = listOf("list", "stat", "delete", "prune")

    /** The outbox's own retention cap; `prune` can only tighten it, never raise it. */
    private const val MAX_OUTBOX_BYTES = 256 * BridgeLimits.MIB

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "list")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        return when (action) {
            "list" -> ApiOutcome.ok(Outbox.toJson(call.context).put("result", "list"))

            "stat" ->
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "stat")
                        .put("count", Outbox.list(call.context).size)
                        .put("bytes", Outbox.totalBytes(call.context)),
                )

            "delete" -> {
                val name = Args.text(call, "name")
                if (name.isEmpty()) {
                    return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "name is required")
                }

                val expected = Args.text(call, "expectedSha256")
                if (expected.isNotEmpty()) {
                    val file = File(Outbox.dir(call.context), name)
                    val actual = runCatching { EvidenceCollector.sha256(file) }.getOrNull()

                    if (actual == null || !actual.equals(expected, ignoreCase = true)) {
                        return ApiOutcome.fail(
                            BridgeErrorKind.INVALID_ARGS,
                            "sha256 mismatch for $name: expected $expected, " +
                                "actual ${actual ?: "unreadable"}",
                        )
                    }
                }

                val deleted = Outbox.delete(call.context, name)

                return ApiOutcome.ok(
                    JSONObject()
                        // A name that is not in the queue is reported as `not_found`
                        // rather than as a successful delete of nothing: a console that
                        // acknowledged the wrong bundle must not read that as "done".
                        .put("result", if (deleted) "deleted" else "not_found")
                        .put("deleted", deleted),
                )
            }

            else -> {
                val maxBytes =
                    Args
                        .long(call, "maxBytes", BridgeLimits.DEFAULT_CAP_BYTES)
                        .coerceIn(BridgeLimits.MIN_CAP_BYTES, MAX_OUTBOX_BYTES)
                val removed = Outbox.pruneTo(call.context, maxBytes)

                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "pruned")
                        .put("removed", removed)
                        .put("bytes", Outbox.totalBytes(call.context)),
                )
            }
        }
    }
}
