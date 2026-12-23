package com.vyzorix.bridge.apis

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import org.json.JSONObject

/**
 * A durable, bounded log of state transitions, as opposed to samples.
 *
 * The bridge already answers "what is true now". This answers "what happened", which
 * is the question a post-mortem actually asks: which processes died and why, when the
 * framework restarted, when the boot identity changed. It is append-only, sequenced so
 * a caller can resume from the last entry it saw, and bounded so it cannot grow without
 * limit on a 2 GB device.
 *
 * Each line is one JSON object: `seq`, `at` (wall clock), `elapsed` (monotonic, the
 * only clock that survives a clock change), `bootId`, `kind`, `detail`, `extra`.
 */
internal object DeviceEventLog {
    private const val MAX_BYTES = 512L * 1024

    /**
     * Ceiling for one query.
     *
     * The log itself is capped at [MAX_BYTES], so reading all of it is bounded; this
     * number is only a guard against a caller asking for the impossible. It is well
     * above what a 512 KiB file holds, because the summary APIs (`last_crash`,
     * `watchdog_state`, `event_log stat`) answer from the whole log and a 500-entry
     * cut silently hid deaths that had scrolled past it.
     */
    const val MAX_QUERY = 5000

    /** How many of the platform's retained exit reasons are read at a start. */
    private const val MAX_EXIT_REASONS = 5

    fun dir(context: Context): File = File(context.filesDir, "diag").apply { mkdirs() }

    private fun logFile(context: Context): File = File(dir(context), "events.jsonl")

    private fun stateFile(context: Context): File = File(dir(context), "events.state")

    /** Called once per process start: rotates if needed, then records this start. */
    @Synchronized
    fun ensureStarted(context: Context) {
        rotateIfNeeded(context)

        val state = readState(context)
        val bootId = bootId()
        val bootChanged =
            state.optString("bootId").isNotEmpty() && state.optString("bootId") != bootId

        // Persist the boot identity first. Writing it at the end from the snapshot read
        // above clobbered the sequence numbers the records in between had advanced, so the
        // log read back as empty — which is how the device test caught it.
        updateState(context) { it.put("bootId", bootId) }

        if (bootChanged) {
            record(context, "device.boot", "boot_id changed", mapOf("bootId" to bootId))
        }
        record(
            context,
            "agent.start",
            "pid ${android.os.Process.myPid()}",
            mapOf("bootId" to bootId, "sdk" to Build.VERSION.SDK_INT.toString()),
        )
        recordOwnExitReasons(context)
    }

    /** Appends one entry. Safe to call from any thread. */
    @Synchronized
    fun record(
        context: Context,
        kind: String,
        detail: String,
        extra: Map<String, String> = emptyMap(),
    ) {
        // Rotation also happens here, not only at process start: a long-lived process
        // that keeps recording would otherwise grow past the cap between restarts,
        // which on a 2 GB device is the difference between a log and a leak.
        rotateIfNeeded(context)

        val seq = readState(context).optLong("seq", 0) + 1
        val entry =
            JSONObject()
                .put("seq", seq)
                .put("at", System.currentTimeMillis())
                .put("elapsed", SystemClock.elapsedRealtime())
                .put("bootId", bootId())
                .put("kind", kind)
                .put("detail", detail)
                .put("extra", JSONObject(extra.toMap()))

        runCatching {
            logFile(context).appendText(entry.toString() + "\n")
            updateState(context) { it.put("seq", seq) }
        }
    }

    /** Entries with `seq` greater than [sinceSeq], oldest first. */
    fun query(
        context: Context,
        sinceSeq: Long,
        limit: Int = MAX_QUERY,
    ): List<JSONObject> {
        val file = logFile(context)
        if (!file.exists()) return emptyList()

        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        val out = ArrayList<JSONObject>()

        for (line in lines) {
            if (line.isBlank()) continue
            val entry = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (entry.optLong("seq") <= sinceSeq) continue
            out.add(entry)
            if (out.size >= limit.coerceIn(1, MAX_QUERY)) break
        }

        return out
    }

    /** How many entries of each `kind` the whole log holds, newest rotation included. */
    fun kinds(context: Context): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        val files = listOf(File(dir(context), "events.1.jsonl"), logFile(context))

        for (file in files) {
            if (!file.exists()) continue
            for (line in runCatching { file.readLines() }.getOrDefault(emptyList())) {
                if (line.isBlank()) continue
                val kind =
                    runCatching { JSONObject(line).optString("kind") }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: continue
                counts[kind] = (counts[kind] ?: 0) + 1
            }
        }

        return counts
    }

    fun sizeBytes(context: Context): Long =
        runCatching { logFile(context).length() }.getOrDefault(0)

    fun lastSeq(context: Context): Long = readState(context).optLong("seq", 0)

    /**
     * Exit reasons for this app's own processes, so a death is recorded even though
     * nothing was running to record it. API 30+ only; older devices simply have none.
     */
    private fun recordOwnExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val since = readState(context).optLong("lastExitAt", 0)
        var newest = since

        runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_REASONS)
        }.getOrDefault(emptyList()).forEach { info ->
            val at = info.timestamp
            if (at <= since) return@forEach

            newest = maxOf(newest, at)
            record(
                context,
                "process.exit",
                info.description ?: "reason ${info.reason}",
                mapOf(
                    "reason" to info.reason.toString(),
                    "status" to info.status.toString(),
                    "importance" to info.importance.toString(),
                    "pssKb" to info.pss.toString(),
                    "rssKb" to info.rss.toString(),
                    "at" to at.toString(),
                ),
            )
        }

        if (newest > since) updateState(context) { it.put("lastExitAt", newest) }
    }

    private fun rotateIfNeeded(context: Context) {
        val file = logFile(context)
        if (file.length() <= MAX_BYTES) return

        runCatching {
            val previous = File(dir(context), "events.1.jsonl")
            previous.delete()
            file.renameTo(previous)
        }
    }

    private fun readState(context: Context): JSONObject =
        runCatching { JSONObject(stateFile(context).readText()) }
            .getOrDefault(JSONObject())

    /** Read-modify-write of the state file, so one field never clobbers another. */
    private fun updateState(
        context: Context,
        block: (JSONObject) -> Unit,
    ) {
        val state = readState(context)
        block(state)
        // Written through a temporary file and renamed, because a torn write is not a
        // cosmetic loss: the state carries the sequence number, and a half-written file
        // parses as empty, restarting `seq` at 1 and making every `since` cursor wrong.
        runCatching {
            val target = stateFile(context)
            val scratch = File(dir(context), "events.state.tmp")
            scratch.writeText(state.toString())
            if (!scratch.renameTo(target)) {
                target.writeText(state.toString())
                scratch.delete()
            }
        }
    }

    fun bootId(): String =
        runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrDefault("")
}
