package com.vyzorix.connector.fs

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.FrameCompression
import com.vyzorix.connector.command.SupervisorReply
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

const val TYPE_FS_REQUEST = "fs_request"

/** Largest single read the supervisor answers; larger reads are looped. */
const val SUPERVISOR_READ = 64 * 1024

/** Ceiling for one bulk read, so a stray `length` cannot exhaust the heap. */
const val MAX_BULK_READ = 8 * 1024 * 1024

/**
 * Serves one filesystem request from the server.
 *
 * The request/response pair is multiplexed over the device socket and correlated by
 * `requestId`; the server holds the browser's HTTP request open until the matching
 * result arrives. A malformed request is dropped rather than answered, because without
 * an id there is nothing to correlate.
 *
 * ## Two encodings, one implementation
 *
 * A newer server sends an [FsFrame] — binary, with the file bytes raw. An older server
 * sends a `fs_request` text frame whose `args.data` and result `data` are base64. Both
 * are served here so a device update does not require a server update: [handle] takes
 * the text frame, [handleBinary] takes the binary one, and each answers in the encoding
 * it was asked in. The serving code under them is shared, so the two cannot drift.
 *
 * The supervisor's own protocol still carries base64 on the device-internal hop. That is
 * a different contract (the container's `android-bin`) and not what this frame removes;
 * what it removes is the base64 on the server↔device hop, which is the leg a browser's
 * download actually pays for.
 */
class FsRequestHandler(
    private val fs: ContainerFs,
    private val send: (String) -> Boolean,
    private val sendBinary: (ByteArray) -> Boolean = { false },
) {
    /** One served request, before it is encoded for whichever transport asked. */
    private data class Reply(
        val ok: Boolean,
        val result: String? = null,
        val error: String? = null,
        /** Raw bytes for a read; empty when the answer carries none. */
        val body: ByteArray = ByteArray(0),
        val eof: Boolean = false,
    )

    /** Serves a legacy `fs_request` text frame and answers in text. */
    fun handle(rawFrame: String): Boolean {
        val raw = FrameCompression.decode(rawFrame) ?: return false

        val request = runCatching { CloudJson.json.parseToJsonElement(raw).jsonObject }.getOrNull()
        if (request == null) return false

        val requestId = (request["requestId"] as? JsonPrimitive)?.content ?: return false
        val op =
            (request["op"] as? JsonPrimitive)?.content
                ?: return replyText(requestId, Reply(ok = false, error = "missing op"))
        val path = (request["path"] as? JsonPrimitive)?.content ?: ""
        val args = (request["args"] as? JsonObject) ?: JsonObject(emptyMap())

        // A text request carries its bytes base64-encoded, the shape an older server sends.
        val body =
            if (op == "write") {
                runCatching { Base64.getDecoder().decode(string(args, "data")) }
                    .getOrElse {
                        return replyText(
                            requestId,
                            Reply(ok = false, error = "args.data is not base64"),
                        )
                    }
            } else {
                ByteArray(0)
            }

        return replyText(requestId, serve(op, path, args, body))
    }

    /** Serves one binary [FsFrame] request and answers in binary. */
    fun handleBinary(rawFrame: ByteArray): Boolean {
        val frame = runCatching { FsFrame.decode(rawFrame) }.getOrNull() ?: return false
        if (frame.type != FsFrame.TYPE_REQUEST) return false

        val request =
            runCatching { CloudJson.json.parseToJsonElement(frame.header).jsonObject }.getOrNull()
                ?: return false

        val requestId = (request["requestId"] as? JsonPrimitive)?.content ?: return false
        val op =
            (request["op"] as? JsonPrimitive)?.content
                ?: return replyBinary(requestId, Reply(ok = false, error = "missing op"))
        val path = (request["path"] as? JsonPrimitive)?.content ?: ""
        val args = (request["args"] as? JsonObject) ?: JsonObject(emptyMap())

        return replyBinary(requestId, serve(op, path, args, frame.body))
    }

    /**
     * Runs one op. [body] is the raw bytes to write, already decoded from whichever
     * transport delivered them; every other op ignores it.
     */
    private fun serve(
        op: String,
        path: String,
        args: JsonObject,
        body: ByteArray,
    ): Reply =
        try {
            when (op) {
                "list" -> fromSupervisor(fs.list(path))
                "stat" -> fromSupervisor(fs.stat(path))
                "read" ->
                    readBulk(
                        path,
                        long(args, "offset", 0),
                        int(args, "length", 0),
                        bool(args, "confirm", false),
                    )
                "write" ->
                    fromSupervisor(
                        fs.write(
                            path,
                            Base64.getEncoder().encodeToString(body),
                            long(args, "offset", 0),
                            bool(args, "truncate", false),
                            bool(args, "append", false),
                            bool(args, "confirm", false),
                            long(args, "expectedMtime", -1),
                            long(args, "expectedSize", -1),
                        ),
                    )
                "mkdir" -> fromSupervisor(fs.mkdir(path, bool(args, "recursive", true)))
                "remove" -> fromSupervisor(fs.remove(path, bool(args, "recursive", false)))
                "rename" ->
                    fromSupervisor(
                        fs.rename(
                            string(args, "from"),
                            string(args, "to"),
                            long(args, "expectedMtime", -1),
                            long(args, "expectedSize", -1),
                            bool(args, "confirm", false),
                        ),
                    )
                "copy" ->
                    fromSupervisor(
                        fs.copy(
                            string(args, "from"),
                            string(args, "to"),
                            bool(args, "overwrite", false),
                            bool(args, "confirm", false),
                        ),
                    )
                else -> Reply(ok = false, error = "unknown op $op")
            }
        } catch (t: Throwable) {
            Reply(ok = false, error = "${t.javaClass.simpleName}: ${t.message}")
        }

    private fun fromSupervisor(reply: SupervisorReply): Reply =
        if (reply.ok) {
            Reply(ok = true, result = reply.result)
        } else {
            Reply(ok = false, error = reply.error ?: "unknown error")
        }

    /**
     * Reads up to [length] bytes, looping the supervisor's read.
     *
     * One supervisor call returns at most [SUPERVISOR_READ] bytes — that is the
     * protocol's per-frame payload bound, and it is why a single `length` larger
     * than 64 KiB used to come back short. The loop keeps the caller's semantics
     * (one request, one `{data,size,eof}` answer) while the transport stays inside
     * its frame limit, so a browser can pull a whole APK or a framework jar without
     * a hundred round trips.
     *
     * A short chunk ends the loop: the supervisor returns fewer bytes than asked
     * only at end of file. A failed chunk is returned as-is, because a partial file
     * presented as complete is worse than an error.
     */
    private fun readBulk(
        path: String,
        offset: Long,
        length: Int,
        confirm: Boolean,
    ): Reply {
        val wanted =
            when {
                length in 1..SUPERVISOR_READ -> length.toLong()
                length <= 0 -> MAX_BULK_READ.toLong()
                else -> minOf(length.toLong(), MAX_BULK_READ.toLong())
            }
        val collected =
            java.io.ByteArrayOutputStream(
                minOf(wanted, SUPERVISOR_READ.toLong()).toInt(),
            )
        var position = offset
        var eof = false

        while (collected.size() < wanted) {
            val ask = minOf(SUPERVISOR_READ.toLong(), wanted - collected.size()).toInt()
            val reply = fs.read(path, position, ask, confirm)
            if (!reply.ok) return fromSupervisor(reply)

            val payload = reply.result ?: return fromSupervisor(reply)
            val chunk =
                decodePayload(payload)
                    ?: return Reply(
                        ok = false,
                        error = "the supervisor's read reply is not decodable at offset $position",
                    )

            if (chunk.isEmpty()) {
                eof = true
                break
            }

            collected.write(chunk)
            position += chunk.size
            if (chunk.size < ask) {
                eof = true
                break
            }
        }

        return Reply(ok = true, body = collected.toByteArray(), eof = eof)
    }

    /**
     * The `data` field of a supervisor read reply, decoded.
     *
     * Returns an empty array only when the field is genuinely absent; a field that is
     * present but undecodable is null, because the earlier version answered `ByteArray(0)`
     * for both and a corrupt chunk then looked exactly like end of file — a silently
     * truncated file presented as a complete one.
     */
    private fun decodePayload(result: String): ByteArray? {
        val json =
            runCatching { CloudJson.json.parseToJsonElement(result).jsonObject }.getOrNull()
                ?: return null
        val encoded = (json["data"] as? JsonPrimitive)?.content ?: return ByteArray(0)

        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }

    /** Answers a legacy request: JSON, with base64 where bytes are involved. */
    private fun replyText(
        requestId: String,
        reply: Reply,
    ): Boolean {
        val body =
            buildJsonObject {
                put("type", "fs_result")
                put("requestId", requestId)
                put("ok", reply.ok)
                if (reply.ok) {
                    when {
                        !reply.body.isEmpty() ->
                            // The legacy shape: the bytes go inside the JSON, base64-encoded.
                            put(
                                "result",
                                buildJsonObject {
                                    put("data", Base64.getEncoder().encodeToString(reply.body))
                                    put("size", reply.body.size.toLong())
                                    put("eof", reply.eof)
                                },
                            )
                        reply.result != null ->
                            put("result", CloudJson.json.parseToJsonElement(reply.result))
                    }
                } else {
                    put("error", reply.error ?: "unknown error")
                }
            }.toString()

        return send(body)
    }

    /** Answers a binary request: a small JSON header, then the bytes raw. */
    private fun replyBinary(
        requestId: String,
        reply: Reply,
    ): Boolean {
        val header =
            buildJsonObject {
                put("requestId", requestId)
                put("ok", reply.ok)
                if (reply.ok) {
                    // Every op answers with the same two fields so a caller does not have
                    // to know whether the op it chose moves bytes.
                    put("size", reply.body.size.toLong())
                    put("eof", reply.eof)
                    if (reply.body.isEmpty()) {
                        reply.result?.let { put("result", CloudJson.json.parseToJsonElement(it)) }
                    }
                } else {
                    put("error", reply.error ?: "unknown error")
                }
            }.toString()

        return sendBinary(FsFrame.encodeResult(header, reply.body))
    }

    private fun string(
        args: JsonObject,
        key: String,
    ): String = (args[key] as? JsonPrimitive)?.content ?: ""

    private fun long(
        args: JsonObject,
        key: String,
        fallback: Long,
    ): Long = (args[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: fallback

    private fun int(
        args: JsonObject,
        key: String,
        fallback: Int,
    ): Int = (args[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: fallback

    private fun bool(
        args: JsonObject,
        key: String,
        fallback: Boolean,
    ): Boolean = (args[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: fallback
}
