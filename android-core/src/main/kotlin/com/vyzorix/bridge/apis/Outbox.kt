package com.vyzorix.bridge.apis

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * A durable local outbox for things that must leave the device later.
 *
 * The device is asleep or offline most of the time, and an evidence bundle is exactly
 * the artefact that must not be lost when the link drops. Files are written here,
 * content-addressed so the same bundle is never queued twice, and a caller collects
 * them over the ordinary filesystem API when connectivity returns. Retention is bounded
 * by count and bytes, oldest first.
 */
internal object Outbox {
    private const val MAX_ITEMS = 32
    private const val MAX_BYTES = 256L * 1024 * 1024

    fun dir(context: Context): File = File(context.filesDir, "outbox").apply { mkdirs() }

    /**
     * Queues [source] under [name]; returns the queued file, or null when it could not
     * be retained.
     *
     * The null case is not hypothetical: an item larger than the byte cap would be
     * written and then immediately pruned, and returning a path to a file that no
     * longer exists is exactly the kind of silent lie this queue exists to avoid.
     */
    fun put(
        context: Context,
        name: String,
        source: File,
    ): File? {
        val digest = sha256(source).take(16)
        val target = File(dir(context), "$digest-$name")

        if (!target.exists()) source.copyTo(target, overwrite = true)
        prune(context)

        return target.takeIf { it.exists() && it.length() == source.length() }
    }

    fun list(context: Context): List<JSONObject> =
        runCatching { dir(context).listFiles()?.toList().orEmpty() }
            .getOrDefault(emptyList())
            .sortedBy { it.lastModified() }
            .map { file ->
                JSONObject()
                    .put("name", file.name)
                    .put("bytes", file.length())
                    .put("at", file.lastModified())
            }

    fun delete(
        context: Context,
        name: String,
    ): Boolean {
        val file = File(dir(context), name)

        return file.parentFile == dir(context) && file.delete()
    }

    fun totalBytes(context: Context): Long =
        runCatching { dir(context).listFiles()?.sumOf { it.length() } ?: 0L }.getOrDefault(0L)

    fun toJson(context: Context): JSONObject {
        val items = list(context)

        return JSONObject()
            .put("items", JSONArray(items))
            .put("count", items.size)
            .put("bytes", totalBytes(context))
    }

    /** Enforces a tighter byte cap than the built-in one; returns how many were removed. */
    fun pruneTo(
        context: Context,
        maxBytes: Long,
    ): Int {
        val files =
            dir(
                context,
            ).listFiles()?.sortedBy { it.lastModified() }.orEmpty().toMutableList()
        var removed = 0

        while (files.isNotEmpty() && files.sumOf { it.length() } > maxBytes) {
            files.removeAt(0).delete()
            removed++
        }

        return removed
    }

    /** Oldest first, until the count and byte caps hold. */
    private fun prune(context: Context) {
        val files =
            dir(
                context,
            ).listFiles()?.sortedBy { it.lastModified() }.orEmpty().toMutableList()

        while (files.size > MAX_ITEMS || files.sumOf { it.length() } > MAX_BYTES) {
            files.removeAt(0).delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BridgeLimits.BUFFER_BYTES.toInt())
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }

        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
