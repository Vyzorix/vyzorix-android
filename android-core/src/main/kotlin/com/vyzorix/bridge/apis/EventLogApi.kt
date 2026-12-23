package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * The recorded history of this device's state transitions.
 *
 * `action=tail` returns the newest entries; `since` continues from a sequence number a
 * caller already has, so a poll never re-reads the log; `stat` answers "how much history
 * is there and of what kind" without transferring it. `kinds` filters, and `sinceAt`
 * filters by wall clock for a caller that has no cursor yet.
 *
 * Read-only: the agent records into this log itself, and a caller cannot inject an entry.
 * That keeps the record evidence rather than commentary.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object EventLogApi : ApiHandler {
    const val NAME = "event_log"

    private val ACTIONS = listOf("tail", "since", "stat")

    private const val DEFAULT_PAGE = 200
    private const val MAX_PAGE = 500

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "tail")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        val kinds = Args.csv(call, "kinds")
        val sinceAt = Args.long(call, "sinceAt", 0L)
        val limit = Args.int(call, "limit", DEFAULT_PAGE).coerceIn(1, MAX_PAGE)

        if (action == "stat") {
            val histogram = JSONObject()
            var total = 0

            for ((kind, count) in DeviceEventLog.kinds(call.context)) {
                histogram.put(kind, count)
                total += count
            }

            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "stat")
                    .put("logBytes", DeviceEventLog.sizeBytes(call.context))
                    .put("lastSeq", DeviceEventLog.lastSeq(call.context))
                    .put("entriesRead", total)
                    .put("kinds", histogram)
                    .put("bootId", DeviceEventLog.bootId()),
            )
        }

        val sinceSeq = if (action == "since") Args.long(call, "sinceSeq", 0L) else 0L
        val matched =
            DeviceEventLog
                .query(call.context, sinceSeq, DeviceEventLog.MAX_QUERY)
                .filter { kinds.isEmpty() || it.optString("kind") in kinds }
                .filter { sinceAt <= 0 || it.optLong("at") >= sinceAt }

        // `since` is a cursor: the caller continues from `lastSeq`, so the oldest
        // entries after it are the ones it must receive. `tail` is the opposite
        // question — what happened most recently — so it takes the newest.
        val entries = if (action == "since") matched.take(limit) else matched.takeLast(limit)

        return ApiOutcome.ok(
            JSONObject()
                .put("result", action)
                .put("entries", JSONArray(entries))
                .put("count", entries.size)
                .put("lastSeq", entries.lastOrNull()?.optLong("seq") ?: sinceSeq)
                .put("logBytes", DeviceEventLog.sizeBytes(call.context))
                .put("filtered", kinds.isNotEmpty() || sinceAt > 0)
                // True when more entries matched than were returned, so a cursor client
                // knows to poll again rather than assume it has caught up.
                .put("more", matched.size > entries.size),
        )
    }
}
