package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONObject

/**
 * Collects a post-mortem archive, or shows what it would collect first.
 *
 * `action=plan` is the inspect step: every source, its tier, and whether this uid can read
 * it — so a caller knows what the bundle will contain before spending the device's memory
 * on it. `action=collect` builds the archive; `action=list` reports what is already queued
 * in the outbox.
 *
 * `include` and `exclude` select by label (`plan` lists them), `maxBytes` bounds the whole
 * collection, and `deliver` decides whether the archive is also queued for collection.
 * Under thermal, battery or memory pressure the call defers with reasons instead of
 * failing, unless `force=true`.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SENSITIVE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object CrashBundleApi : ApiHandler {
    const val NAME = "crash_bundle"

    private val ACTIONS = listOf("plan", "collect", "list")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "collect")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        if (action == "list") {
            return ApiOutcome.ok(Outbox.toJson(call.context).put("result", "list"))
        }

        if (action == "plan") {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "plan")
                    .put("sources", EvidenceCollector.plan())
                    .put("labels", EvidenceCollector.labels().joinToString(",")),
            )
        }

        val include = Args.csv(call, "include").toSet()
        val exclude = Args.csv(call, "exclude").toSet()
        val unknown = (include + exclude) - EvidenceCollector.labels().toSet()
        if (unknown.isNotEmpty()) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "unknown source labels ${unknown.joinToString(",")}; " +
                    "valid: ${EvidenceCollector.labels().joinToString(",")}",
            )
        }

        val gate = ResourceGate.check(call.context, ResourceGate.Work.HEAVY)
        if (!gate.allow && !Args.bool(call, "force", false)) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "deferred")
                    .put("reasons", gate.toJson().optJSONArray("reasons"))
                    .put("detail", "the device is under pressure; pass force=true to collect"),
            )
        }

        val maxBytes =
            Args
                .long(call, "maxBytes", BridgeLimits.DEFAULT_CAP_BYTES)
                .coerceIn(BridgeLimits.MIN_CAP_BYTES, BridgeLimits.MAX_CAP_BYTES)
        val outcome = EvidenceCollector.collect(call.context, include, exclude, maxBytes)
        val queued =
            if (Args.bool(call, "deliver", true)) {
                Outbox.put(call.context, outcome.archive.name, outcome.archive)
            } else {
                null
            }

        // The archive lives in `files/diag` until it is delivered. Once the outbox holds
        // a copy it is the outbox's job to keep it, so the staging file is removed —
        // otherwise every collection leaves a multi-megabyte zip behind on a device that
        // is short of space by definition.
        if (queued != null) outcome.archive.delete()

        return ApiOutcome.ok(
            outcome.manifest
                .put("result", "collected")
                .put("queued", queued?.name ?: JSONObject.NULL)
                .put(
                    "detail",
                    when {
                        queued != null -> "queued in the outbox; collect it with outbox list"
                        Args.bool(call, "deliver", true) ->
                            "the archive is larger than the outbox cap; it is at " +
                                outcome.archive.path
                        else -> "deliver=false: the archive is at ${outcome.archive.path}"
                    },
                ).put("outboxCount", Outbox.list(call.context).size)
                .put("maxBytes", maxBytes),
        )
    }
}
