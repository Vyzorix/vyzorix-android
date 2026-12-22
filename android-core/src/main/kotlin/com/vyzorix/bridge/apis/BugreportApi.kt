package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import org.json.JSONObject

/**
 * The platform's `bugreport`, with an honest fallback when it is refused.
 *
 * `dumpstate` is the most complete artefact Android offers — `SYSTEM_LAST_KMSG`, the
 * watchdog dumps, every service dump — and it needs the shell tier (uid 2000). So this API
 * has three modes:
 *
 *  * `full` — run `dumpstate` and report the refusal if it is refused. Nothing is
 *    fabricated.
 *  * `readable` — skip it and produce the archive of what this uid *can* read, which is
 *    the same collection `crash_bundle` makes, queued in the outbox.
 *  * `auto` (default) — try `full`, and fall back to `readable` when it is refused, with
 *    the refusal recorded in the answer.
 *
 * The answer always says which of the three happened. A partial report that names what it
 * is missing is worth more than an empty one that looks complete.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object BugreportApi : ApiHandler {
    const val NAME = "bugreport"

    private val ACTIONS = listOf("plan", "run")
    private val MODES = listOf("auto", "full", "readable")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "run")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)
        val mode = Args.text(call, "mode", "auto").lowercase()
        if (mode !in MODES) {
            return ApiOutcome.fail(
                com.vyzorix.bridge.BridgeErrorKind.INVALID_ARGS,
                "mode must be one of ${MODES.joinToString("|")}",
            )
        }

        if (action == "plan") {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "plan")
                    .put("mode", mode)
                    .put("shellTier", ShellTierHolder.get()?.available(call.context) ?: false)
                    .put("argv", "dumpstate -d -p -z -o <app files>/bugreport-<stamp>.zip")
                    .put(
                        "detail",
                        "dumpstate needs the shell tier; readable mode always produces a " +
                            "bundle of what this uid can read",
                    ),
            )
        }

        val gate = ResourceGate.check(call.context, ResourceGate.Work.HEAVY)
        if (!gate.allow && !Args.bool(call, "force", false)) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "deferred")
                    .put("reasons", gate.toJson().optJSONArray("reasons")),
            )
        }

        val full =
            if (mode == "readable") {
                Full.Unavailable("skipped: readable mode")
            } else {
                tryFull(call)
            }

        if (mode == "full") {
            return ApiOutcome.ok(
                full
                    .describe()
                    .put("result", full.wire)
                    .put("mode", mode),
            )
        }

        if (mode == "auto" && full is Full.Collected) {
            return ApiOutcome.ok(
                full
                    .describe()
                    .put("result", full.wire)
                    .put("mode", mode),
            )
        }

        // readable, or auto after a refusal: produce the part that is reachable.
        val outcome = EvidenceCollector.collect(call.context)
        val queued = Outbox.put(call.context, outcome.archive.name, outcome.archive)
        if (queued != null) outcome.archive.delete()

        return ApiOutcome.ok(
            outcome.manifest
                .put("result", "partial")
                .put("mode", mode)
                .put("dumpstate", full.reason)
                .put("queued", queued?.name ?: JSONObject.NULL)
                .put(
                    "detail",
                    "this is what the app uid can read; the full dumpstate artefact needs " +
                        "the shell tier",
                ),
        )
    }

    /**
     * What an attempted `dumpstate` produced.
     *
     * Three outcomes, kept apart because they mean different things: the archive, a run
     * that started and failed (which has output worth showing), and a tier that was not
     * there at all.
     */
    private sealed class Full(
        val wire: String,
    ) {
        /** One line saying what happened, for a caller that does not read the detail. */
        abstract val reason: String

        abstract fun describe(): JSONObject

        class Collected(
            val queued: File,
            val bytes: Long,
            val sha256: String,
        ) : Full("collected") {
            override val reason: String
                get() = "the archive is queued in the outbox"

            override fun describe(): JSONObject =
                JSONObject()
                    .put("tier", SHELL_TIER)
                    .put("queued", queued.name)
                    .put("bytes", bytes)
                    .put("sha256", sha256)
                    .put("detail", "dumpstate produced the archive and it is in the outbox")
        }

        class Failed(
            val exit: Int,
            val output: String,
            override val reason: String,
        ) : Full("failed") {
            override fun describe(): JSONObject =
                JSONObject()
                    .put("tier", SHELL_TIER)
                    .put("exit", exit)
                    .put("output", output)
                    .put("detail", reason)
        }

        class Unavailable(
            override val reason: String,
        ) : Full("denied") {
            override fun describe(): JSONObject = JSONObject().put("detail", reason)
        }
    }

    /**
     * Runs `dumpstate` through the device shell and keeps the archive it writes.
     *
     * `dumpstate -o` writes the report to a file, so the bytes never pass through this
     * process: piping a whole device dump into memory is how a 2 GB device loses the
     * process that was trying to diagnose it. The tier does the writing; this only names
     * the file, bounds it, and queues it.
     *
     * The tier is a one-time pairing a person performs, so its absence is reported as a
     * refusal with the reason, never as an empty success.
     */
    private fun tryFull(call: ApiCall): Full {
        val context = call.context
        val tier = ShellTierHolder.get()
        if (tier == null || !tier.available(context)) {
            return Full.Unavailable("unavailable: the shell tier is not paired")
        }

        val timeout =
            Args
                .long(call, "timeoutMs", DEFAULT_TIMEOUT_MS)
                .coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val maxBytes =
            Args
                .long(call, "maxBytes", BridgeLimits.DEFAULT_CAP_BYTES)
                .coerceIn(BridgeLimits.MIN_CAP_BYTES, BridgeLimits.MAX_CAP_BYTES)
        val target =
            File(DeviceEventLog.dir(context), "bugreport-${System.currentTimeMillis()}.zip")

        val run = tier.run(context, "dumpstate -d -p -z -o ${target.path}", timeout)
        val output = run.output.trim().take(EVIDENCE_CHARS)

        if (run.error != null) {
            target.delete()

            return Full.Unavailable("the shell tier could not run: ${run.error}")
        }
        if (run.timedOut) {
            target.delete()

            return Full.Failed(run.exit, output, "dumpstate timed out after ${timeout}ms")
        }
        if (run.exit != 0) {
            target.delete()

            return Full.Failed(run.exit, output, "dumpstate exited ${run.exit}")
        }
        if (!target.isFile || target.length() == 0L) {
            target.delete()

            return Full.Failed(run.exit, output, "dumpstate produced no archive")
        }

        val bytes = target.length()
        if (bytes > maxBytes) {
            target.delete()

            return Full.Unavailable("the archive is $bytes bytes, over the $maxBytes cap")
        }

        val digest = runCatching { EvidenceCollector.sha256(target) }.getOrNull()
        val queued = Outbox.put(context, target.name, target)
        if (queued != null) target.delete()

        if (queued == null || digest == null) {
            return Full.Unavailable("the archive could not be queued in the outbox")
        }

        return Full.Collected(queued, bytes, digest)
    }

    private const val SHELL_TIER = "shell"
    private const val EVIDENCE_CHARS = 400

    /** A whole-device dump takes minutes on a slow device; these bound the wait. */
    private const val DEFAULT_TIMEOUT_MS = 120_000L
    private const val MIN_TIMEOUT_MS = 1_000L
    private const val MAX_TIMEOUT_MS = 300_000L
}
