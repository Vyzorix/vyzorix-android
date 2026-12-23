package com.vyzorix.bridge.apis

import android.os.SystemClock
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * Is the agent itself healthy, and if it died, why?
 *
 * `action=state` is the current picture: uptime, boot identity, how many times this
 * process has started in the window, and the last exit reason. `action=history` returns
 * the recorded starts and exits themselves, so a console can plot a flapping agent.
 *
 * Restart counts come from the durable log rather than a counter in memory, which is the
 * only way they can survive the death they describe.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object WatchdogStateApi : ApiHandler {
    const val NAME = "watchdog_state"

    private val ACTIONS = listOf("state", "history")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "state")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        val window =
            Args
                .long(call, "window", DAY_MS)
                .coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS)
        val since = System.currentTimeMillis() - window
        val events = DeviceEventLog.query(call.context, 0, DeviceEventLog.MAX_QUERY)
        val starts = events.filter { it.optString("kind") == "agent.start" }
        val exits = events.filter { it.optString("kind") == "process.exit" }
        val restarts = starts.count { it.optLong("at") >= since }

        if (action == "history") {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "history")
                    .put("windowMs", window)
                    .put("starts", JSONArray(starts))
                    .put("exits", JSONArray(exits))
                    .put("count", starts.size + exits.size),
            )
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "state")
                .put("alive", true)
                .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
                .put("bootId", DeviceEventLog.bootId())
                .put("lastSeq", DeviceEventLog.lastSeq(call.context))
                .put("logBytes", DeviceEventLog.sizeBytes(call.context))
                .put("windowMs", window)
                .put("startsInWindow", restarts)
                .put("lastStart", starts.lastOrNull() ?: JSONObject.NULL)
                .put("lastExit", exits.lastOrNull() ?: JSONObject.NULL)
                .put(
                    "verdict",
                    when {
                        restarts <= 1 -> "stable"
                        restarts <= 3 -> "restarted"
                        else -> "crash_looping"
                    },
                ),
        )
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val MIN_WINDOW_MS = 60_000L
    private const val MAX_WINDOW_MS = 30 * DAY_MS
}
