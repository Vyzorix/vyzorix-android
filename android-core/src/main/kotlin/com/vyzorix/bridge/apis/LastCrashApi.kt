package com.vyzorix.bridge.apis

import android.os.Build
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The cheap answer to "did anything die?", and the evidence half of it.
 *
 * `action=summary` is the poll: deaths, boot changes and agent starts inside the window,
 * plus whether the evidence directories hold anything newer. `action=evidence` lists what
 * is there — file names, sizes, times — without collecting it; `crash_bundle` is what
 * collects. Keeping them apart is what makes the poll cheap enough to run often.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LastCrashApi : ApiHandler {
    const val NAME = "last_crash"

    private val ACTIONS = listOf("summary", "evidence")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "summary")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        val window =
            Args
                .long(call, "window", DEFAULT_WINDOW_MS)
                .coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS)
        val since = System.currentTimeMillis() - window

        if (action == "evidence") {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "evidence")
                    .put("windowMs", window)
                    .put("sources", evidence(since, list = true)),
            )
        }

        val events =
            DeviceEventLog
                .query(call.context, 0, DeviceEventLog.MAX_QUERY)
                .filter { it.optLong("at") >= since }
        val deaths = events.filter { it.optString("kind") == "process.exit" }
        val boots = events.filter { it.optString("kind") == "device.boot" }
        val starts = events.filter { it.optString("kind") == "agent.start" }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "summary")
                .put(
                    "verdict",
                    when {
                        deaths.isEmpty() && boots.isEmpty() -> "quiet"
                        boots.isNotEmpty() -> "restarted"
                        else -> "deaths"
                    },
                ).put("windowMs", window)
                .put("deaths", JSONArray(deaths))
                .put("bootChanges", JSONArray(boots))
                .put("agentStarts", JSONArray(starts))
                .put("evidence", evidence(since, list = false))
                .put("sdk", Build.VERSION.SDK_INT),
        )
    }

    /** The evidence directories: readable or not, and what is in them. */
    private fun evidence(
        since: Long,
        list: Boolean,
    ): JSONArray {
        val array = JSONArray()

        for (path in EVIDENCE_PATHS) {
            val file = File(path)
            val files =
                runCatching { file.listFiles()?.sortedByDescending { it.lastModified() } }
                    .getOrNull()
                    .orEmpty()
            val newest = files.maxOfOrNull { it.lastModified() } ?: file.lastModified()

            val entry =
                JSONObject()
                    .put("path", path)
                    .put("readable", file.canRead())
                    .put("newestAt", newest)
                    .put("newerThanWindow", newest > since)

            if (list && file.canRead()) {
                entry.put(
                    "files",
                    JSONArray(
                        files.take(MAX_FILES).map { item ->
                            JSONObject()
                                .put("name", item.name)
                                .put("bytes", item.length())
                                .put("at", item.lastModified())
                        },
                    ),
                )
            }
            array.put(entry)
        }

        return array
    }

    private const val MIN_WINDOW_MS = 60_000L
    private const val DEFAULT_WINDOW_MS = 24L * 60 * 60 * 1000
    private const val MAX_WINDOW_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_FILES = 20

    private val EVIDENCE_PATHS =
        listOf("/data/tombstones", "/data/anr", "/data/system/dropbox", "/sys/fs/pstore")
}
