package com.vyzorix.bridge.apis

import android.content.Context
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where a sibling app hands the agent a finding to publish.
 *
 * The agent is the only app with a cloud link, so anything a sibling learns has to pass
 * through it. This is that door, and it is deliberately narrow: one named report at a
 * time, a bounded payload, validated as JSON before it is stored, journalled so the
 * arrival is part of the device's history, and readable back by the console.
 *
 * It is reachable only over the signature-gated bridge, so "who may post" is answered by
 * the signing certificate rather than by a token. What is stored is what the sibling
 * said, attributed to it — the agent does not interpret it.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object AgentReportApi : ApiHandler {
    const val NAME = "agent_report"

    private val ACTIONS = listOf("post", "read", "list", "collect")
    private val KIND = Regex("[a-z0-9][a-z0-9_.]{0,39}")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "list")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        return when (action) {
            "post" -> post(call)
            "collect" -> collect(call)
            "read" -> read(call)
            else -> ApiOutcome.ok(list(call.context))
        }
    }

    private fun post(call: ApiCall): ApiOutcome {
        val kind = Args.text(call, "kind").lowercase()
        if (!KIND.matches(kind)) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "kind must match ${KIND.pattern}",
            )
        }

        val payload = Args.text(call, "payload")
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        if (payloadBytes > MAX_PAYLOAD) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "payload is $payloadBytes bytes; the cap is $MAX_PAYLOAD",
            )
        }

        // A report that is not JSON cannot be read back by anything, so it is refused at
        // the door rather than stored as a blob nobody can parse.
        val parsed =
            runCatching { JSONObject(payload) }.getOrNull()
                ?: return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "payload must be a JSON object",
                )

        val source = Args.text(call, "source", "external").take(MAX_SOURCE_CHARS)
        val record =
            JSONObject()
                .put("kind", kind)
                .put("source", source)
                .put("at", System.currentTimeMillis())
                .put("payload", parsed)

        dir(call.context).resolve("$kind.json").writeText(record.toString())
        prune(call.context)
        DeviceEventLog.record(
            call.context,
            "external.$kind",
            "$source reported",
            mapOf("bytes" to payloadBytes.toString()),
        )

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "posted")
                .put("kind", kind)
                .put("at", record.optLong("at")),
        )
    }

    /**
     * Launches the probe headlessly and stores what it reports.
     *
     * The probe has no activity to start, so "launch" here means bind its Messenger
     * service, ask for one measurement and keep the answer. A probe signed with another
     * certificate is refused by the platform, which is reported as `unavailable` with the
     * reason rather than as an empty success.
     */
    private fun collect(call: ApiCall): ApiOutcome {
        val kind = Args.text(call, "kind", "softlock_state").lowercase()
        if (!KIND.matches(kind)) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "kind must match ${KIND.pattern}",
            )
        }

        val timeout =
            Args
                .long(call, "timeoutMs", DEFAULT_TIMEOUT_MS)
                .coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val result = PeerBridge.run(call.context, timeout)

        if (!result.ok || result.json == null) {
            // Installed but not startable means the probe is in the stopped state: the
            // platform will not let the agent start it. A notification the user taps is the
            // only way out, and it is the last interaction this ever needs.
            //
            // Only for that case. A signature mismatch is also "installed but no answer",
            // and telling the user to tap would send them to a notification that cannot
            // help — the two APKs have to be signed with the same key.
            if (result.failure in START_PROBLEMS && PeerBridge.installed(call.context)) {
                val notificationId = ProbeNotification.post(call.context)

                return ApiOutcome.ok(
                    JSONObject()
                        .put("result", "pending_user")
                        .put("kind", kind)
                        .put("notificationId", notificationId ?: JSONObject.NULL)
                        .put(
                            "detail",
                            "the probe is installed but has never run, so the platform will " +
                                "not start it; tap the notification on the device once",
                        ),
                )
            }

            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "unavailable")
                    .put("kind", kind)
                    .put("detail", result.error ?: "the probe returned nothing"),
            )
        }

        val parsed =
            runCatching { JSONObject(result.json) }.getOrNull()
                ?: return ApiOutcome.ok(
                    JSONObject()
                        .put("result", "unavailable")
                        .put("kind", kind)
                        .put("detail", "the probe's answer is not a JSON object"),
                )

        // A prompt from an earlier attempt has done its job: the probe answered, so
        // leaving "tap once to enable" on screen asks for something already done.
        ProbeNotification.cancel(call.context)

        val record =
            JSONObject()
                .put("kind", kind)
                .put("source", PeerBridge.PROBE_PACKAGE)
                .put("at", System.currentTimeMillis())
                .put("payload", parsed)

        dir(call.context).resolve("$kind.json").writeText(record.toString())
        prune(call.context)
        DeviceEventLog.record(
            call.context,
            "external.$kind",
            "${PeerBridge.PROBE_PACKAGE} answered a collect",
            mapOf("bytes" to reportedBytes(result.json)),
        )

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "collected")
                .put("kind", kind)
                .put("source", PeerBridge.PROBE_PACKAGE)
                .put("payload", parsed),
        )
    }

    private fun read(call: ApiCall): ApiOutcome {
        val kind = Args.text(call, "kind").lowercase()
        // Validated here as well as on the write paths: `kind` becomes a file name, and an
        // unvalidated one (`../../shared_prefs/x`) reads app-private files outside this
        // directory and hands them back over the bridge.
        if (!KIND.matches(kind)) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "kind must match ${KIND.pattern}",
            )
        }

        val file = dir(call.context).resolve("$kind.json")

        if (!file.isFile) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "absent")
                    .put("kind", kind)
                    .put("detail", "nothing has been reported under that kind"),
            )
        }

        val stored =
            runCatching { JSONObject(file.readText()) }.getOrNull()
                ?: return ApiOutcome.fail(
                    BridgeErrorKind.INTERNAL,
                    "the stored report is unreadable",
                )

        return ApiOutcome.ok(stored.put("result", "read"))
    }

    private fun list(context: Context): JSONObject {
        val files = dir(context).listFiles()?.sortedBy { it.name }.orEmpty()
        val array = JSONArray()

        for (file in files) {
            val stored = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            array.put(
                JSONObject()
                    .put("kind", stored.optString("kind"))
                    .put("source", stored.optString("source"))
                    .put("at", stored.optLong("at"))
                    .put("bytes", file.length()),
            )
        }

        return JSONObject().put("result", "list").put("reports", array).put("count", array.length())
    }

    private fun dir(context: Context): File = File(context.filesDir, "external").apply { mkdirs() }

    /** Oldest first, so one noisy sibling cannot fill the device. */
    private fun prune(context: Context) {
        val files =
            dir(
                context,
            ).listFiles()?.sortedBy { it.lastModified() }.orEmpty().toMutableList()

        while (files.size > MAX_REPORTS) files.removeAt(0).delete()
    }

    private const val MAX_PAYLOAD = 8 * 1024
    private const val MAX_REPORTS = 16

    /** The byte length of a payload, which is what the caps and the journal count. */
    private fun reportedBytes(json: String): String =
        json.toByteArray(Charsets.UTF_8).size.toString()

    /** A source label is an attribution, not a paragraph. */
    private const val MAX_SOURCE_CHARS = 64

    /** A probe measurement reads /proc and a few sysfs nodes; this bounds the wait. */
    private const val DEFAULT_TIMEOUT_MS = 5_000L
    private const val MIN_TIMEOUT_MS = 500L
    private const val MAX_TIMEOUT_MS = 30_000L

    /**
     * The failures one tap can fix: the probe is installed but the platform will not start
     * it, because the package has never been launched.
     */
    private val START_PROBLEMS =
        setOf(
            PeerBridge.Failure.BIND_REFUSED,
            PeerBridge.Failure.TIMEOUT,
            PeerBridge.Failure.NO_ANSWER,
        )
}
