@file:Suppress("ktlint:standard:max-line-length", "ktlint:standard:chain-method-continuation")

package com.vyzorix.connector.fs

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.command.SupervisorReply
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FsRequestHandlerTest {
    private class FakeFs : ContainerFs {
        val calls = mutableListOf<String>()
        var reply = SupervisorReply(true, "{\"path\":\"/\",\"entries\":[]}", null)

        /** When set, `read` serves this content instead of [reply], one page at a time. */
        var file: ByteArray? = null

        /** The last `write` payload, as the supervisor receives it (base64). */
        var writtenData: String = ""
        var page = SUPERVISOR_READ

        override fun list(path: String): SupervisorReply {
            calls += "list:$path"

            return reply
        }

        override fun stat(path: String): SupervisorReply {
            calls += "stat:$path"

            return reply
        }

        override fun read(
            path: String,
            offset: Long,
            length: Int,
            confirm: Boolean,
        ): SupervisorReply {
            calls += "read:$path:$offset:$length:$confirm"

            val content = file ?: return reply
            val from = offset.coerceAtMost(content.size.toLong()).toInt()
            val to = minOf(content.size, from + minOf(length.takeIf { it > 0 } ?: page, page))
            val slice = content.copyOfRange(from, to)
            val encoded = java.util.Base64.getEncoder().encodeToString(slice)

            return SupervisorReply(
                true,
                "{\"data\":\"$encoded\",\"size\":${slice.size},\"eof\":${to >= content.size}}",
                null,
            )
        }

        override fun write(
            path: String,
            dataBase64: String,
            offset: Long,
            truncate: Boolean,
            append: Boolean,
            confirm: Boolean,
            expectedMtime: Long,
            expectedSize: Long,
        ): SupervisorReply {
            calls += "write:$path:$offset:$truncate:$append:$confirm:$expectedMtime:$expectedSize"
            writtenData = dataBase64

            return reply
        }

        override fun mkdir(
            path: String,
            recursive: Boolean,
        ): SupervisorReply {
            calls += "mkdir:$path:$recursive"

            return reply
        }

        override fun remove(
            path: String,
            recursive: Boolean,
        ): SupervisorReply {
            calls += "remove:$path:$recursive"

            return reply
        }

        override fun rename(
            from: String,
            to: String,
            expectedMtime: Long,
            expectedSize: Long,
            confirm: Boolean,
        ): SupervisorReply {
            calls += "rename:$from:$to:$expectedMtime:$expectedSize:$confirm"

            return reply
        }

        override fun copy(
            from: String,
            to: String,
            overwrite: Boolean,
            confirm: Boolean,
        ): SupervisorReply {
            calls += "copy:$from:$to:$overwrite:$confirm"

            return reply
        }
    }

    private val sent = mutableListOf<String>()
    private val frames = mutableListOf<ByteArray>()
    private val fs = FakeFs()
    private val handler =
        FsRequestHandler(
            fs = fs,
            send = { text ->
                sent += text
                true
            },
            sendBinary = { frame ->
                frames += frame
                true
            },
        )

    private fun request(
        op: String,
        path: String = "",
        args: String = "{}",
        id: String = "r1",
    ): String =
        "{\"type\":\"fs_request\",\"requestId\":\"$id\",\"op\":\"$op\"," +
            "\"path\":\"$path\",\"args\":$args}"

    private fun reply() = CloudJson.json.parseToJsonElement(sent.single()).jsonObject

    @Test
    fun `routes list and embeds the result`() {
        assertTrue(handler.handle(request("list", "/home/apps")))
        assertEquals(listOf("list:/home/apps"), fs.calls)

        val body = reply()
        assertEquals("fs_result", (body["type"] as JsonPrimitive).content)
        assertEquals("r1", (body["requestId"] as JsonPrimitive).content)
        assertEquals("true", (body["ok"] as JsonPrimitive).content)
        assertEquals("/", (body["result"]!!.jsonObject["path"] as JsonPrimitive).content)
    }

    @Test
    fun `read passes offset and length`() {
        handler.handle(request("read", "/etc/passwd", "{\"offset\":10,\"length\":64}"))
        assertEquals(listOf("read:/etc/passwd:10:64:false"), fs.calls)
    }

    @Test
    fun `a bulk read loops the supervisor and returns one answer`() {
        val content = ByteArray(200_000) { (it % 251).toByte() }
        fs.file = content

        assertTrue(handler.handle(request("read", "/big.apk", "{\"length\":200000}")))

        // 64 KiB, 64 KiB, 64 KiB and the 3,392-byte tail.
        assertEquals(
            listOf(
                "read:/big.apk:0:65536:false",
                "read:/big.apk:65536:65536:false",
                "read:/big.apk:131072:65536:false",
                "read:/big.apk:196608:3392:false",
            ),
            fs.calls,
        )

        val result = reply()["result"]!!.jsonObject
        val data = java.util.Base64.getDecoder().decode((result["data"] as JsonPrimitive).content)
        assertEquals(200_000, data.size)
        assertArrayEquals(content, data)
        assertEquals("200000", (result["size"] as JsonPrimitive).content)
        assertEquals("false", (result["eof"] as JsonPrimitive).content)
    }

    @Test
    fun `a bulk read stops at end of file`() {
        fs.file = ByteArray(10) { it.toByte() }

        assertTrue(handler.handle(request("read", "/small.txt", "{\"length\":655360}")))

        assertEquals(listOf("read:/small.txt:0:65536:false"), fs.calls)

        val result = reply()["result"]!!.jsonObject
        assertEquals("10", (result["size"] as JsonPrimitive).content)
        assertEquals("true", (result["eof"] as JsonPrimitive).content)
    }

    @Test
    fun `a bulk read reports a failed chunk`() {
        fs.reply = SupervisorReply(false, null, "cannot open /big.apk: Permission denied")

        assertTrue(handler.handle(request("read", "/big.apk", "{\"length\":200000}")))

        val body = reply()
        assertEquals("false", (body["ok"] as JsonPrimitive).content)
        assertEquals(
            "cannot open /big.apk: Permission denied",
            (body["error"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `write passes its flags`() {
        handler.handle(
            request(
                "write",
                "/tmp/x",
                "{\"data\":\"aGk=\",\"offset\":3,\"truncate\":true,\"append\":false}",
            ),
        )
        assertEquals(listOf("write:/tmp/x:3:true:false:false:-1:-1"), fs.calls)
    }

    @Test
    fun `mkdir and remove use their recursive defaults`() {
        handler.handle(request("mkdir", "/a/b"))
        handler.handle(request("remove", "/a/b"))
        assertEquals(listOf("mkdir:/a/b:true", "remove:/a/b:false"), fs.calls)
    }

    @Test
    fun `rename uses from and to`() {
        handler.handle(request("rename", "", "{\"from\":\"/a\",\"to\":\"/b\"}"))
        assertEquals(listOf("rename:/a:/b:-1:-1:false"), fs.calls)
    }

    @Test
    fun `copy passes its flags`() {
        handler.handle(
            request(
                "copy",
                "",
                "{\"from\":\"/a\",\"to\":\"/b\",\"overwrite\":true,\"confirm\":false}",
            ),
        )
        assertEquals(listOf("copy:/a:/b:true:false"), fs.calls)
    }

    @Test
    fun `an error reply is reported`() {
        fs.reply = SupervisorReply(false, null, "cannot open /nope: No such file or directory")

        assertTrue(handler.handle(request("list", "/nope")))

        val body = reply()
        assertEquals("false", (body["ok"] as JsonPrimitive).content)
        assertEquals(
            "cannot open /nope: No such file or directory",
            (body["error"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `an unknown op is an error`() {
        assertTrue(handler.handle(request("frobnicate", "/")))

        val body = reply()
        assertEquals("false", (body["ok"] as JsonPrimitive).content)
        assertTrue((body["error"] as JsonPrimitive).content.contains("unknown op"))
    }

    @Test
    fun `a request with no id is dropped`() {
        assertFalse(handler.handle("{\"type\":\"fs_request\",\"op\":\"list\"}"))
        assertTrue(sent.isEmpty())
    }

    // --- the binary transport -------------------------------------------------

    private fun binaryRequest(
        op: String,
        path: String = "",
        args: String = "{}",
        id: String = "r1",
        body: ByteArray = ByteArray(0),
    ): ByteArray =
        FsFrame.encode(
            FsFrame.TYPE_REQUEST,
            "{\"requestId\":\"$id\",\"op\":\"$op\",\"path\":\"$path\",\"args\":$args}",
            body,
        )

    private fun binaryReply(): FsFrame.Frame = FsFrame.decode(frames.single())

    @Test
    fun `a binary list answers in binary with its result in the header`() {
        fs.reply = SupervisorReply(true, "{\"path\":\"/\",\"entries\":[]}", null)

        assertTrue(handler.handleBinary(binaryRequest("list", "/")))

        // Nothing was sent as text: the answer travelled on the binary channel.
        assertTrue(sent.isEmpty())

        val frame = binaryReply()
        assertEquals(FsFrame.TYPE_RESULT, frame.type)
        assertEquals(0, frame.body.size)

        val header = CloudJson.json.parseToJsonElement(frame.header).jsonObject
        assertEquals("true", (header["ok"] as JsonPrimitive).content)
        assertEquals("r1", (header["requestId"] as JsonPrimitive).content)
        assertEquals(
            "/",
            ((header["result"] as JsonObject)["path"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `a binary read returns the bytes raw, with no base64 anywhere`() {
        val content = ByteArray(200_000) { (it % 251).toByte() }
        fs.file = content

        assertTrue(handler.handleBinary(binaryRequest("read", "/big.apk", "{\"length\":200000}")))

        val frame = binaryReply()
        assertArrayEquals(content, frame.body)

        val header = CloudJson.json.parseToJsonElement(frame.header).jsonObject
        assertEquals("200000", (header["size"] as JsonPrimitive).content)
        assertEquals("false", (header["eof"] as JsonPrimitive).content)
        assertFalse("the header must not carry the payload", header.containsKey("data"))
    }

    @Test
    fun `a binary write takes its bytes from the frame body`() {
        val payload = "hello, raw bytes".toByteArray()

        assertTrue(handler.handleBinary(binaryRequest("write", "/x.txt", body = payload)))

        // The supervisor still speaks base64, so the boundary is here and nowhere else.
        assertEquals(
            java.util.Base64.getEncoder().encodeToString(payload),
            fs.writtenData,
        )
        val header = CloudJson.json.parseToJsonElement(binaryReply().header).jsonObject
        assertEquals("true", (header["ok"] as JsonPrimitive).content)
    }

    @Test
    fun `a binary error carries its reason in the header`() {
        fs.reply = SupervisorReply(false, null, "cannot open /nope: Permission denied")

        assertTrue(handler.handleBinary(binaryRequest("stat", "/nope")))

        val header = CloudJson.json.parseToJsonElement(binaryReply().header).jsonObject
        assertEquals("false", (header["ok"] as JsonPrimitive).content)
        assertEquals(
            "cannot open /nope: Permission denied",
            (header["error"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `a malformed binary frame is dropped without an answer`() {
        assertFalse(handler.handleBinary(byteArrayOf(0x02, 0x01)))
        assertTrue(frames.isEmpty())
    }

    @Test
    fun `a binary result frame is not treated as a request`() {
        assertFalse(handler.handleBinary(FsFrame.encodeResult("{\"requestId\":\"r1\"}")))
        assertTrue(frames.isEmpty())
    }
}
