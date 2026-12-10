@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.fs

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.command.SupervisorReply
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FsRequestHandlerTest {
    private class FakeFs : ContainerFs {
        val calls = mutableListOf<String>()
        var reply = SupervisorReply(true, "{\"path\":\"/\",\"entries\":[]}", null)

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

            return reply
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
    private val fs = FakeFs()
    private val handler =
        FsRequestHandler(fs) { text ->
            sent += text
            true
        }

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
}
