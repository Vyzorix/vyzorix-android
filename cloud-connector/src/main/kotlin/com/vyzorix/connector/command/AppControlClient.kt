package com.vyzorix.connector.command

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.vyzorix.connector.cloud.CloudJson
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The supervisor's structured reply: a success result or an error, never both. */
data class SupervisorReply(
    val ok: Boolean,
    val result: String?,
    val error: String?,
)

/**
 * Runs a command against the the Vyzorix CLI supervisor's control socket.
 *
 * The supervisor lives inside the container and speaks the repo's framed protocol
 * (`[4B length][1B type][payload]`, JSON payload) over a unix socket at
 * `/home/apps/supervisor.sock` — which is `files/apps/supervisor.sock` on the host,
 * because that is what the proot launcher binds to `/home/apps`.
 *
 * ## Why this is a client, not a call into the supervisor
 *
 * The supervisor is a separate process inside the container, and the connector runs
 * in the app process. There is no shared memory between them; the socket is the
 * whole interface, and it is the same one the `app-*` CLI uses. Reaching into the
 * supervisor any other way would mean the connector and the CLI disagreed about the
 * protocol, which is exactly the drift the CLI's design avoids.
 *
 * ## Why it returns a failure rather than throwing
 *
 * A missing socket is a normal state, not a fault: the supervisor may not be
 * installed (an APK built without the toolchain), may be restarting, or the container
 * may be absent. The user needs to be told which, and `CommandOutcome.failed`
 * carries it. Throwing would be caught by the dispatcher and reported as a crash,
 * which hides the reason.
 */
class AppControlClient(
    /** The control socket on the host filesystem. */
    private val socketPath: File,
    /** How long a call may take before it is reported as a timeout. */
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
) {
    /**
     * Sends one request and returns the supervisor's `result`, or a failure.
     *
     * `args` is a pre-encoded JSON object body, because the caller knows its own
     * arguments and building them twice would be a second place to get the escaping
     * wrong.
     */
    fun call(
        op: String,
        args: Map<String, String> = emptyMap(),
    ): CommandOutcome {
        val argsJson =
            buildJsonObject {
                for ((key, value) in args) put(key, value)
            }.toString()
        val reply = callRaw(op, argsJson)

        return if (reply.ok) {
            CommandOutcome.ok(reply.result.orEmpty())
        } else {
            CommandOutcome.failed(reply.error ?: "unknown error")
        }
    }

    /**
     * Sends one request with an already-encoded JSON argument object.
     *
     * The filesystem ops need numbers and nested fields, which the string-only [call]
     * cannot express; the framing stays in one place for both.
     */
    fun callRaw(
        op: String,
        argsJson: String,
    ): SupervisorReply {
        val request = buildRequest(op, argsJson)

        val socket = LocalSocket()
        try {
            val address =
                LocalSocketAddress(
                    socketPath.absolutePath,
                    LocalSocketAddress.Namespace.FILESYSTEM,
                )
            socket.connect(address)
        } catch (e: IOException) {
            runCatching { socket.close() }

            return SupervisorReply(
                ok = false,
                result = null,
                error = "cannot reach the app runtime at $socketPath: ${e.message}",
            )
        }

        return try {
            exchange(socket, request)
        } catch (e: IOException) {
            SupervisorReply(
                ok = false,
                result = null,
                error = "app runtime call failed: ${e.message}",
            )
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun exchange(
        socket: LocalSocket,
        request: String,
    ): SupervisorReply {
        val body = request.toByteArray(Charsets.UTF_8)

        socket.soTimeout = timeoutMs

        val out: OutputStream = socket.outputStream
        val header = java.nio.ByteBuffer.allocate(HEADER_SIZE)
        header.putInt(body.size)
        header.put(FRAME_REQUEST)
        writeAll(out, header.array())
        writeAll(out, body)

        val input: InputStream = socket.inputStream

        val replyHeader = readFully(input, HEADER_SIZE)
        if (replyHeader == null) {
            return SupervisorReply(
                false,
                null,
                "the app runtime closed the connection without replying",
            )
        }
        val length = ByteBuffer.wrap(replyHeader).int
        if (length < 0 || length > MAX_PAYLOAD) {
            return SupervisorReply(false, null, "the app runtime sent an oversized reply ($length)")
        }

        val payload = readFully(input, length)
        if (payload == null) {
            return SupervisorReply(false, null, "the app runtime closed the connection mid-reply")
        }

        return parseReply(String(payload, Charsets.UTF_8))
    }

    /**
     * Turns the supervisor's `{"ok":bool,"result":…|"error":…}` into an outcome.
     *
     * A malformed reply is a failure with the text, not an exception: the user
     * needs to see what came back, and a supervisor built from a different revision
     * is a real possibility.
     */
    private fun parseReply(reply: String): SupervisorReply {
        val parsed =
            try {
                CloudJson.json.parseToJsonElement(reply).jsonObject
            } catch (e: Exception) {
                return SupervisorReply(
                    false,
                    null,
                    "unreadable reply from the app runtime: $reply (${e.message})",
                )
            }

        val ok = (parsed["ok"] as? JsonPrimitive)?.content?.toBoolean() ?: false
        if (!ok) {
            return SupervisorReply(
                false,
                null,
                (parsed["error"] as? JsonPrimitive)?.content ?: "unknown error",
            )
        }

        val result = parsed["result"]
        val text =
            when (result) {
                is JsonPrimitive -> result.content
                null -> ""
                else -> result.toString()
            }

        return SupervisorReply(true, text, null)
    }

    private fun buildRequest(
        op: String,
        argsJson: String,
    ): String {
        val args =
            if (argsJson.isBlank()) {
                JsonObject(emptyMap())
            } else {
                CloudJson.json.parseToJsonElement(argsJson).jsonObject
            }

        return buildJsonObject {
            put("op", op)
            for ((key, value) in args) put(key, value)
        }.toString()
    }

    private fun writeAll(
        out: OutputStream,
        bytes: ByteArray,
    ) {
        out.write(bytes)
        out.flush()
    }

    /** Reads exactly `size` bytes, or null at EOF. */
    private fun readFully(
        input: InputStream,
        size: Int,
    ): ByteArray? {
        if (size == 0) return ByteArray(0)

        val buffer = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buffer, read, size - read)
            if (n < 0) return null
            read += n
        }

        return buffer
    }

    private companion object {
        const val HEADER_SIZE = 5
        const val FRAME_REQUEST: Byte = 0x01
        const val MAX_PAYLOAD = 1 shl 20
        const val DEFAULT_TIMEOUT_MS = 10_000
    }
}
