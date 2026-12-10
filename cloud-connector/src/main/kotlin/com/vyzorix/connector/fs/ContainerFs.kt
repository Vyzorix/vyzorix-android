package com.vyzorix.connector.fs

import com.vyzorix.connector.command.AppControlClient
import com.vyzorix.connector.command.SupervisorReply
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The container's filesystem, as the supervisor sees it.
 *
 * Every call is an `fs.*` op on the supervisor's control socket, so it runs inside
 * the container's `proot` namespace. That is what makes the file manager and the
 * shell resolve the same tree: they are one process view, not two translators.
 */
interface ContainerFs {
    fun list(path: String): SupervisorReply

    fun stat(path: String): SupervisorReply

    fun read(
        path: String,
        offset: Long,
        length: Int,
        confirm: Boolean,
    ): SupervisorReply

    fun write(
        path: String,
        dataBase64: String,
        offset: Long,
        truncate: Boolean,
        append: Boolean,
        confirm: Boolean,
        expectedMtime: Long,
        expectedSize: Long,
    ): SupervisorReply

    fun mkdir(
        path: String,
        recursive: Boolean,
    ): SupervisorReply

    fun remove(
        path: String,
        recursive: Boolean,
    ): SupervisorReply

    fun rename(
        from: String,
        to: String,
        expectedMtime: Long,
        expectedSize: Long,
        confirm: Boolean,
    ): SupervisorReply

    fun copy(
        from: String,
        to: String,
        overwrite: Boolean,
        confirm: Boolean,
    ): SupervisorReply
}

class SupervisorContainerFs(
    private val control: AppControlClient,
) : ContainerFs {
    override fun list(path: String): SupervisorReply =
        control.callRaw("fs.list", args { put("path", path) })

    override fun stat(path: String): SupervisorReply =
        control.callRaw("fs.stat", args { put("path", path) })

    override fun read(
        path: String,
        offset: Long,
        length: Int,
        confirm: Boolean,
    ): SupervisorReply =
        control.callRaw(
            "fs.read",
            args {
                put("path", path)
                put("offset", offset)
                put("length", length)
                put("confirm", confirm)
            },
        )

    override fun write(
        path: String,
        dataBase64: String,
        offset: Long,
        truncate: Boolean,
        append: Boolean,
        confirm: Boolean,
        expectedMtime: Long,
        expectedSize: Long,
    ): SupervisorReply =
        control.callRaw(
            "fs.write",
            args {
                put("path", path)
                put("data", dataBase64)
                put("offset", offset)
                put("truncate", truncate)
                put("append", append)
                put("confirm", confirm)
                put("expectedMtime", expectedMtime)
                put("expectedSize", expectedSize)
            },
        )

    override fun mkdir(
        path: String,
        recursive: Boolean,
    ): SupervisorReply =
        control.callRaw(
            "fs.mkdir",
            args {
                put("path", path)
                put("recursive", recursive)
            },
        )

    override fun remove(
        path: String,
        recursive: Boolean,
    ): SupervisorReply =
        control.callRaw(
            "fs.remove",
            args {
                put("path", path)
                put("recursive", recursive)
            },
        )

    override fun rename(
        from: String,
        to: String,
        expectedMtime: Long,
        expectedSize: Long,
        confirm: Boolean,
    ): SupervisorReply =
        control.callRaw(
            "fs.rename",
            args {
                put("from", from)
                put("to", to)
                put("expectedMtime", expectedMtime)
                put("expectedSize", expectedSize)
                put("confirm", confirm)
            },
        )

    override fun copy(
        from: String,
        to: String,
        overwrite: Boolean,
        confirm: Boolean,
    ): SupervisorReply =
        control.callRaw(
            "fs.copy",
            args {
                put("from", from)
                put("to", to)
                put("overwrite", overwrite)
                put("confirm", confirm)
            },
        )

    private fun args(build: JsonObjectBuilder.() -> Unit): String =
        buildJsonObject(build).toString()
}
