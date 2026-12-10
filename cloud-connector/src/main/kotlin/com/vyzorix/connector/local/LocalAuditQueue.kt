package com.vyzorix.connector.local

import com.vyzorix.connector.cloud.CloudJson
import java.io.File
import kotlinx.serialization.Serializable

/**
 * One local-mode audit event, shaped exactly as the server's
 * `TerminalLocalAuditEvent`.
 *
 * Local mode is the browser talking to this device's loopback port, so the server
 * never sees the request that produced the event. The device records it here and
 * the server accepts the flush on reconnect, which is what keeps an offline
 * session or file write in the audit trail (R-L-11).
 */
@Serializable
data class LocalAuditEvent(
    val kind: String,
    val userId: String,
    val sessionId: String = "",
    val grantId: String = "",
    val op: String = "",
    val path: String = "",
    val reason: String = "",
    val recording: Boolean = false,
    val mode: String = "local",
    val result: String = RESULT_SUCCESS,
    val at: Long = 0,
) {
    companion object {
        const val KIND_SESSION = "session"
        const val KIND_FILE = "file"
        const val RESULT_SUCCESS = "success"
        const val RESULT_FAILURE = "failure"
        const val RESULT_DENIED = "denied"
    }
}

/**
 * The bounded, on-disk queue of events waiting for a flush.
 *
 * It is on disk because the reason it exists is a device with no network: a
 * process death while offline must not lose what it was holding. It is bounded
 * because a device left offline for a week must not grow an unbounded file, and
 * the newest events are the ones that describe what just happened, so the oldest
 * are dropped first.
 */
class LocalAuditQueue(
    private val file: File,
    private val limit: Int = MAX_EVENTS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var events: MutableList<LocalAuditEvent> = load()

    /** Appends an event, dropping the oldest when the queue is full. */
    fun record(event: LocalAuditEvent) {
        synchronized(lock) {
            val stamped = if (event.at > 0) event else event.copy(at = now())
            events.add(stamped)
            while (events.size > limit) {
                events.removeAt(0)
            }
            persist()
        }
    }

    /** A snapshot of what is waiting, oldest first. */
    fun pending(): List<LocalAuditEvent> = synchronized(lock) { events.toList() }

    fun size(): Int = synchronized(lock) { events.size }

    /**
     * Drops [count] events from the front after the server accepted them.
     *
     * By count, not by value: two identical events are legitimate (the same
     * command run twice), so removing "the ones that were sent" would drop a
     * different pair than the ones the server now holds.
     */
    fun discard(count: Int) {
        if (count <= 0) return

        synchronized(lock) {
            repeat(minOf(count, events.size)) { events.removeAt(0) }
            persist()
        }
    }

    private fun load(): MutableList<LocalAuditEvent> {
        if (!file.isFile) return mutableListOf()

        val loaded = mutableListOf<LocalAuditEvent>()
        runCatching {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                runCatching {
                    CloudJson.json.decodeFromString(LocalAuditEvent.serializer(), line)
                }.getOrNull()?.let(loaded::add)
            }
        }

        // A file that cannot be read is treated as empty rather than fatal: an
        // unreadable audit buffer must not stop the terminal from working.
        return loaded.takeLast(limit).toMutableList()
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(
                events.joinToString("\n") {
                    CloudJson.outbound.encodeToString(LocalAuditEvent.serializer(), it)
                },
            )
            if (!temp.renameTo(file)) {
                file.writeText(temp.readText())
                temp.delete()
            }
        }
    }

    companion object {
        /** Matches the server's per-flush cap so a full queue is one accepted batch. */
        const val MAX_EVENTS = 512
    }
}
