package com.vyzorix.connector.fs

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.FrameCompression
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

const val TYPE_FS_REQUEST = "fs_request"

/**
 * Serves one `fs_request` frame from the server.
 *
 * The request/response pair is multiplexed over the device socket and correlated by
 * `requestId`; the server holds the browser's HTTP request open until the matching
 * `fs_result` arrives. A malformed request is dropped rather than answered, because
 * without an id there is nothing to correlate.
 */
class FsRequestHandler(
    private val fs: ContainerFs,
    private val send: (String) -> Boolean,
) {
    fun handle(rawFrame: String): Boolean {
        val raw = FrameCompression.decode(rawFrame) ?: return false

        val request = runCatching { CloudJson.json.parseToJsonElement(raw).jsonObject }.getOrNull()
        if (request == null) return false

        val requestId = (request["requestId"] as? JsonPrimitive)?.content ?: return false
        val op =
            (request["op"] as? JsonPrimitive)?.content
                ?: return reply(requestId, ok = false, error = "missing op")
        val path = (request["path"] as? JsonPrimitive)?.content ?: ""
        val args = (request["args"] as? JsonObject) ?: JsonObject(emptyMap())

        val result =
            try {
                when (op) {
                    "list" -> fs.list(path)
                    "stat" -> fs.stat(path)
                    "read" ->
                        fs.read(
                            path,
                            long(args, "offset", 0),
                            int(args, "length", 0),
                            bool(args, "confirm", false),
                        )
                    "write" ->
                        fs.write(
                            path,
                            string(args, "data"),
                            long(args, "offset", 0),
                            bool(args, "truncate", false),
                            bool(args, "append", false),
                            bool(args, "confirm", false),
                            long(args, "expectedMtime", -1),
                            long(args, "expectedSize", -1),
                        )
                    "mkdir" -> fs.mkdir(path, bool(args, "recursive", true))
                    "remove" -> fs.remove(path, bool(args, "recursive", false))
                    "rename" ->
                        fs.rename(
                            string(args, "from"),
                            string(args, "to"),
                            long(args, "expectedMtime", -1),
                            long(args, "expectedSize", -1),
                            bool(args, "confirm", false),
                        )
                    "copy" ->
                        fs.copy(
                            string(args, "from"),
                            string(args, "to"),
                            bool(args, "overwrite", false),
                            bool(args, "confirm", false),
                        )
                    else -> return reply(requestId, ok = false, error = "unknown op $op")
                }
            } catch (t: Throwable) {
                return reply(
                    requestId,
                    ok = false,
                    error = "${t.javaClass.simpleName}: ${t.message}",
                )
            }

        return reply(requestId, result.ok, result.result, result.error)
    }

    private fun reply(
        requestId: String,
        ok: Boolean,
        result: String? = null,
        error: String? = null,
    ): Boolean {
        val body =
            buildJsonObject {
                put("type", "fs_result")
                put("requestId", requestId)
                put("ok", ok)
                if (ok && result != null) {
                    put("result", CloudJson.json.parseToJsonElement(result))
                }
                if (!ok) {
                    put("error", error ?: "unknown error")
                }
            }.toString()

        return send(body)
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
