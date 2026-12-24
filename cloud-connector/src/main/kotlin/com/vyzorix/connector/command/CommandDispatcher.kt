package com.vyzorix.connector.command

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.CommandResultFrame
import com.vyzorix.connector.cloud.FrameCompression
import com.vyzorix.connector.cloud.RawJson
import com.vyzorix.connector.cloud.Signatures
import com.vyzorix.connector.cloud.TYPE_DEVICE_CONFIG
import com.vyzorix.connector.cloud.frameTypeOf
import com.vyzorix.connector.config.PinnedServerKeys
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Verifies and routes a command frame from the server.
 *
 * The order is the point: **verify the signature first, then act**. A command
 * frame is an instruction to run something on the device, so an unverified frame
 * is not a command — it is an attacker's command, and executing it would hand
 * whoever sent it the device's privilege.
 *
 * Two things are deliberately explicit:
 *
 *  - An **unknown command type reports failed**, never silence. The architecture
 *    requires it: a device that drops a command it does not implement leaves
 *    the user watching it sit `delivered` forever, with no signal that nothing
 *    ran. Reporting failed is what makes the gap visible.
 *  - A **bad signature is refused without executing**, and the result is not
 *    reported as a failure of the command — it never was a command. The frame is
 *    dropped.
 */
class CommandDispatcher(
    private val deviceId: String,
    private val pinnedServerKeys: PinnedServerKeys,
    private val executors: Map<String, CommandExecutor>,
    /**
     * Wall clock, injected so a test can pin it. The freshness check compares the
     * frame's `timestamp` against this.
     */
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * How far a frame's timestamp may be from now.
     *
     * A signed frame is valid forever unless the receiver bounds it, so a frame
     * captured from a log or a dead connection could otherwise be replayed later.
     * Generous, because a device clock can be minutes off; the nonce cache is the
     * primary control and this is the backstop that survives its eviction.
     */
    private val maxSkewMs: Long = DEFAULT_MAX_SKEW_MS,
    /** Size of the nonce cache. Old entries evict; freshness covers the gap. */
    replayWindow: Int = DEFAULT_REPLAY_WINDOW,
) {
    /**
     * Nonces seen recently, oldest evicted first.
     *
     * A replay is the *identical* frame, so its nonce repeats. A server retry is a
     * fresh frame — new nonce, new signature, same `dispatchId` — and must still run,
     * which is why the dedupe key is the nonce and not the dispatch id.
     */
    private val seenNonces = BoundedSet(replayWindow)

    /** Insertion-ordered, bounded, and synchronized: frames can arrive on two paths. */
    private class BoundedSet(
        private val max: Int,
    ) {
        private val entries =
            object : LinkedHashMap<String, Boolean>(max.coerceAtLeast(1), 0.75f, false) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) =
                    size > max
            }

        /** True when [value] was not already present. */
        @Synchronized
        fun add(value: String): Boolean = entries.put(value, true) == null
    }

    /**
     * Convenience for a single key, so a test or a single-key build need not build a
     * keyring. The verification path is the same either way.
     */
    constructor(
        deviceId: String,
        serverPublicKey: PublicKey,
        executors: Map<String, CommandExecutor>,
        clock: () -> Long = System::currentTimeMillis,
        maxSkewMs: Long = DEFAULT_MAX_SKEW_MS,
        replayWindow: Int = DEFAULT_REPLAY_WINDOW,
    ) : this(
        deviceId,
        PinnedServerKeys.parse(
            java.util.Base64.getEncoder().encodeToString(serverPublicKey.encoded).let { b64 ->
                "-----BEGIN PUBLIC KEY-----\n$b64\n-----END PUBLIC KEY-----\n"
            },
        ),
        executors,
        clock,
        maxSkewMs,
        replayWindow,
    )

    /** What handling a frame produced, for the caller to send back over the socket. */
    sealed class Handled {
        /** A command ran (or was reported failed); [result] goes back to the server. */
        class Result(
            val result: CommandResultFrame,
        ) : Handled()

        /** A config frame; the caller applies [document]. */
        class Config(
            val version: Int,
            val document: String,
        ) : Handled()

        /** The frame was refused; nothing to send. */
        class Dropped(
            val reason: String,
        ) : Handled()

        /**
         * The frame is not addressed to the device as a command: nothing to verify and
         * nothing to send.
         *
         * The server echoes device telemetry back to connected clients as a `broadcast`
         * frame, which carries no `command`. Treating that as an unsigned command
         * reported a signature failure on every telemetry tick. It is neither a command
         * nor a refusal, so it is ignored.
         */
        class Ignored(
            val reason: String,
        ) : Handled()
    }

    /**
     * Handles one inbound text frame.
     *
     * [raw] is the frame's exact bytes: the signature covers `args` verbatim, so it
     * is read from the raw text rather than a re-encoded form.
     */
    fun handle(rawFrame: String): Handled {
        val raw = FrameCompression.decode(rawFrame) ?: return Handled.Dropped("frame did not parse")

        val type = frameTypeOf(raw) ?: return Handled.Dropped("frame has no type")

        if (type == TYPE_DEVICE_CONFIG) {
            return handleConfig(raw)
        }

        val frame = decode(raw) ?: return Handled.Dropped("command frame did not parse")

        // A command frame always carries a non-empty `command`: the server sets both
        // `type` and `command` to the command name. A frame without one is not a
        // command — the server's telemetry `broadcast` echo is the case seen in the
        // field — so it is ignored rather than verified and refused. This is what
        // keeps a non-command frame from being reported as a signature failure.
        if (frame.command.isEmpty()) {
            return Handled.Ignored("not a command frame (type=$type)")
        }

        return handleCommand(raw, frame)
    }

    @Suppress("SwallowedException")
    private fun handleConfig(raw: String): Handled {
        val frame = decode(raw) ?: return Handled.Dropped("config frame did not parse")

        if (!verifySignature(frame, raw)) {
            return Handled.Dropped("config frame signature invalid")
        }

        if (!isFresh(frame.timestamp)) {
            return Handled.Dropped("config frame is stale")
        }
        // A config is idempotent, so a replay only wastes work; the check is here for
        // consistency and to keep the same cache authoritative for both frame types.
        if (frame.nonce.isNotEmpty() && !seenNonces.add(frame.nonce)) {
            return Handled.Dropped("config frame replayed")
        }

        val argsRaw =
            RawJson.field(raw, "args") ?: return Handled.Dropped("config frame has no args")

        val args =
            try {
                CloudJson.json.parseToJsonElement(argsRaw).jsonObject
            } catch (e: Exception) {
                return Handled.Dropped("config args did not parse: ${e.message}")
            }

        val document =
            (args["document"] as? JsonPrimitive)?.content
                ?: return Handled.Dropped("config has no document")
        val version = (args["version"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0

        return Handled.Config(version, document)
    }

    private fun handleCommand(
        raw: String,
        frame: ParsedFrame,
    ): Handled {
        if (!verifySignature(frame, raw)) {
            return Handled.Dropped("command frame signature invalid")
        }

        // Verified, so the fields are the server's: freshness and replay may now be
        // judged on them. Doing this before verification would let an unauthenticated
        // frame poison the nonce cache.
        if (!isFresh(frame.timestamp)) {
            return Handled.Dropped("command frame is stale")
        }
        if (frame.nonce.isEmpty()) {
            return Handled.Dropped("command frame has no nonce")
        }
        if (!seenNonces.add(frame.nonce)) {
            return Handled.Dropped("command frame replayed")
        }

        if (frame.dispatchId.isEmpty()) {
            return Handled.Dropped("command frame has no dispatchId")
        }

        val argsRaw = RawJson.field(raw, "args") ?: "{}"

        val executor =
            executors[frame.command]
                ?: return Handled.Result(
                    // An unknown type is reported failed, not dropped: the user must
                    // learn the command did not run. See the class comment.
                    CommandResultFrame(
                        dispatchId = frame.dispatchId,
                        success = false,
                        output = "unsupported command type: ${frame.command}",
                    ),
                )

        val outcome =
            try {
                executor.execute(argsRaw)
            } catch (t: Throwable) {
                CommandOutcome.failed("${t.javaClass.simpleName}: ${t.message}")
            }

        return Handled.Result(
            CommandResultFrame(
                dispatchId = frame.dispatchId,
                success = outcome.success,
                output = outcome.output,
            ),
        )
    }

    /** True when [timestampMs] is within [maxSkewMs] of now. Zero means "absent". */
    private fun isFresh(timestampMs: Long): Boolean {
        if (timestampMs <= 0) return false

        val delta = clock() - timestampMs

        return delta in -maxSkewMs..maxSkewMs
    }

    /**
     * Verifies the frame's signature over `CommandCanonical`.
     *
     * The canonical string is built from the frame's own fields plus the raw `args`
     * text, exactly as the server built it. A device that re-encoded `args` would
     * compute a different string and refuse a genuine command, so the raw substring
     * is load-bearing.
     */
    @Suppress("SwallowedException")
    private fun verifySignature(
        frame: ParsedFrame,
        raw: String,
    ): Boolean {
        if (frame.signature.isEmpty()) return false

        val argsRaw = RawJson.field(raw, "args") ?: ""

        val canonical =
            Signatures.command(
                dispatchId = frame.dispatchId,
                deviceId = deviceId,
                command = frame.command,
                timestampMs = frame.timestamp,
                nonce = frame.nonce,
                args = argsRaw,
            )

        // Try every pinned key: during a rotation the server may sign with either.
        // A command that verifies under one of them is authentic; one that verifies
        // under none is not a command and is dropped.

        return pinnedServerKeys.anyVerifies { key ->
            try {
                val sig = Base64.getDecoder().decode(frame.signature)
                val verifier = Signature.getInstance("SHA256withECDSA")
                verifier.initVerify(key)
                verifier.update(canonical.toByteArray(Charsets.UTF_8))
                verifier.verify(sig)
            } catch (t: Throwable) {
                // Any failure — bad base64, wrong key, unsupported curve — means the
                // signature does not verify under this key. That is the entire answer,
                // so nothing is carried out of the catch.
                false
            }
        }
    }

    @Suppress("SwallowedException")
    private fun decode(raw: String): ParsedFrame? {
        val obj =
            try {
                CloudJson.json.parseToJsonElement(raw).jsonObject
            } catch (e: Exception) {
                // Unparseable: the caller drops the frame. The message is not carried
                // further because a malformed frame is not a diagnosable event.
                return null
            }

        fun str(key: String): String = (obj[key] as? JsonPrimitive)?.content ?: ""

        val timestamp = (obj["timestamp"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0

        return ParsedFrame(
            dispatchId = str("dispatchId"),
            command = str("command"),
            nonce = str("nonce"),
            signature = str("signature"),
            timestamp = timestamp,
        )
    }

    /**
     * The frame's fields as the signature covers them. The device id is not among
     * them: it is the dispatcher's own, supplied once at construction, and the
     * server includes it in the canonical string — so a frame signed for another
     * device fails here.
     */
    private class ParsedFrame(
        val dispatchId: String,
        val command: String,
        val nonce: String,
        val signature: String,
        val timestamp: Long,
    )

    companion object {
        /**
         * How far a frame's timestamp may be from the device clock.
         *
         * Fifteen minutes, not seconds: a device that has just booted or has no NTP
         * can be minutes out, and refusing a genuine command is its own outage. The
         * nonce cache is the primary replay control; this bounds the window in which
         * an evicted nonce could still be replayed.
         */
        const val DEFAULT_MAX_SKEW_MS = 15 * 60 * 1000L

        /** Nonces remembered for replay detection, oldest evicted first. */
        const val DEFAULT_REPLAY_WINDOW = 4096
    }
}
