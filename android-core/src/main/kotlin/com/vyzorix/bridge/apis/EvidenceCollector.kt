package com.vyzorix.bridge.apis

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Collects a post-mortem into one hashed archive, and says what it could not collect.
 *
 * The interesting part is the refusals. An app uid cannot read tombstones, an ANR trace
 * or the dropbox; a shell tier can; root can read the vendor blackbox partitions too.
 * Reporting `refused: <reason>` per path is what turns "no data" into a tier decision,
 * instead of an empty zip that looks like a healthy device.
 */
internal object EvidenceCollector {
    enum class Tier(
        val wire: String,
    ) {
        APP("app"),
        SHELL("shell"),
        ROOT("root"),
    }

    private data class Source(
        val label: String,
        val path: String,
        val tier: Tier,
        val directory: Boolean = false,
    )

    private val SOURCES =
        listOf(
            Source("tombstones", "/data/tombstones", Tier.SHELL, directory = true),
            Source("anr", "/data/anr", Tier.SHELL, directory = true),
            Source("dropbox", "/data/system/dropbox", Tier.SHELL, directory = true),
            Source("pstore", "/sys/fs/pstore", Tier.ROOT, directory = true),
            Source("last_kmsg", "/proc/last_kmsg", Tier.SHELL),
            Source("blackbox", "/blackbox", Tier.ROOT, directory = true),
            Source(
                "rescueparty",
                "/blackbox/unisoc-stability/rescueParty",
                Tier.ROOT,
                directory = true,
            ),
        )

    private const val MAX_ENTRIES = 2000
    private const val MAX_FILE_BYTES = 16L * 1024 * 1024
    private const val LOGCAT_MAX_BYTES = 1024L * 1024
    private const val LOGCAT_TIMEOUT_MS = 8_000L

    data class Outcome(
        /** Never null: a collection always leaves a zip, even when every source was refused. */
        val archive: File,
        val manifest: JSONObject,
    )

    /** What a collection would attempt, without collecting it. */
    fun plan(): JSONArray {
        val array = JSONArray()

        for (source in SOURCES) {
            val file = File(source.path)
            array.put(
                JSONObject()
                    .put("label", source.label)
                    .put("path", source.path)
                    .put("tier", source.tier.wire)
                    .put("directory", source.directory)
                    .put("exists", file.exists())
                    .put("readable", file.canRead()),
            )
        }

        return array
    }

    fun labels(): List<String> = SOURCES.map { it.label }

    /**
     * Builds the archive. [maxBytes] bounds the whole collection so a runaway directory
     * cannot fill the device that is already short of space.
     */
    fun collect(
        context: Context,
        include: Set<String> = emptySet(),
        exclude: Set<String> = emptySet(),
        maxBytes: Long = BridgeLimits.DEFAULT_CAP_BYTES,
    ): Outcome {
        val stamp = System.currentTimeMillis()
        val archive = File(DeviceEventLog.dir(context), "evidence-$stamp.zip")
        val entries = JSONArray()
        var written = 0L
        var refused = 0

        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            written += logcat(zip, entries, maxBytes)

            for (source in SOURCES) {
                if (include.isNotEmpty() && source.label !in include) continue
                if (source.label in exclude) continue

                val file = File(source.path)
                val budget = maxBytes - written
                val verdict =
                    when {
                        !file.exists() -> "absent"
                        !file.canRead() -> {
                            refused++
                            "refused: needs the ${source.tier.wire} tier"
                        }
                        source.directory ->
                            collectDirectory(zip, source, file, entries, budget)
                        else -> collectFile(zip, source, file, entries, budget)
                    }

                if (verdict != null) {
                    entries.put(
                        JSONObject()
                            .put("label", source.label)
                            .put("path", source.path)
                            .put("tier", source.tier.wire)
                            .put("verdict", verdict),
                    )
                }

                // The budget is what has actually been written, not what the archive
                // file claims: the stream is buffered and `length()` lags behind.
                written += collectedBytes(entries, source.label)
            }
        }

        val manifest =
            JSONObject()
                .put("archive", archive.name)
                .put("archiveBytes", archive.length())
                .put("sha256", sha256(archive))
                .put("entries", entries)
                .put("refusedCount", refused)
                .put("at", stamp)

        return Outcome(archive, manifest)
    }

    /** The byte count the entry for [label] recorded, or zero when it recorded none. */
    private fun collectedBytes(
        entries: JSONArray,
        label: String,
    ): Long {
        for (index in entries.length() - 1 downTo 0) {
            val entry = entries.optJSONObject(index) ?: continue
            if (entry.optString("label") == label) return entry.optLong("bytes")
        }

        return 0
    }

    /**
     * This app's own logcat view, bounded. On an unprivileged build it is only its own uid.
     *
     * The read is bounded rather than "read everything then trim": `logcat -b all -d` can
     * be tens of megabytes on a device that has been up for weeks, and `readText()`
     * would materialise all of it before the `take` threw most away. A process that
     * outlives [LOGCAT_TIMEOUT_MS] is destroyed, so a stuck reader cannot hold the call.
     */
    private fun logcat(
        zip: ZipOutputStream,
        entries: JSONArray,
        budget: Long,
    ): Long {
        val limit = minOf(LOGCAT_MAX_BYTES, budget.coerceAtLeast(0)).toInt()
        val output =
            runCatching {
                val process =
                    ProcessBuilder("logcat", "-b", "all", "-d", "-t", "4000")
                        .redirectErrorStream(true)
                        .start()

                val bytes = readBounded(process.inputStream, limit)
                val finished =
                    process.waitFor(LOGCAT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (!finished) process.destroyForcibly()
                bytes
            }.getOrDefault(ByteArray(0))

        runCatching {
            zip.putNextEntry(ZipEntry("logcat.txt"))
            try {
                zip.write(output)
            } finally {
                zip.closeEntry()
            }
        }

        entries.put(
            JSONObject()
                .put("label", "logcat")
                .put("path", "logcat -b all -d")
                .put("tier", Tier.APP.wire)
                .put(
                    "verdict",
                    if (output.isEmpty()) "refused: no readable buffers" else "collected",
                ).put("bytes", output.size),
        )

        return output.size.toLong()
    }

    /** Up to [limit] bytes from [input], never more, so a huge stream cannot be buffered. */
    private fun readBounded(
        input: java.io.InputStream,
        limit: Int,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(limit, BridgeLimits.BUFFER_BYTES.toInt()))
        val buffer = ByteArray(BridgeLimits.SMALL_BUFFER_BYTES.toInt())
        var remaining = limit

        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }

        return out.toByteArray()
    }

    private fun collectFile(
        zip: ZipOutputStream,
        source: Source,
        file: File,
        entries: JSONArray,
        budget: Long,
    ): String? {
        if (file.length() > MAX_FILE_BYTES || file.length() > budget) {
            return "skipped: ${file.length()} bytes exceeds the budget"
        }

        runCatching {
            zip.putNextEntry(ZipEntry(source.label))
            try {
                file.inputStream().use { it.copyTo(zip) }
            } finally {
                // A half-written entry left open makes every later `putNextEntry` write
                // into it; closing here keeps the archive readable when one file fails.
                zip.closeEntry()
            }
        }.onFailure { return "refused: ${it.javaClass.simpleName}" }

        entries.put(
            JSONObject()
                .put("label", source.label)
                .put("path", source.path)
                .put("tier", source.tier.wire)
                .put("verdict", "collected")
                .put("bytes", file.length()),
        )

        return null
    }

    private fun collectDirectory(
        zip: ZipOutputStream,
        source: Source,
        dir: File,
        entries: JSONArray,
        budget: Long,
    ): String? {
        val files =
            runCatching {
                dir
                    .walkTopDown()
                    .filter { it.isFile }
                    .take(MAX_ENTRIES)
                    .toList()
            }.getOrDefault(emptyList())
        var bytes = 0L
        var skipped = 0

        for (file in files) {
            if (bytes >= budget || file.length() > MAX_FILE_BYTES) {
                skipped++

                continue
            }
            val name = source.label + "/" + file.relativeTo(dir).path

            runCatching {
                zip.putNextEntry(ZipEntry(name))
                try {
                    file.inputStream().use { it.copyTo(zip) }
                } finally {
                    zip.closeEntry()
                }
                bytes += file.length()
            }.onFailure { skipped++ }
        }

        entries.put(
            JSONObject()
                .put("label", source.label)
                .put("path", source.path)
                .put("tier", source.tier.wire)
                .put("verdict", if (files.isEmpty()) "empty" else "collected")
                .put("files", files.size)
                .put("bytes", bytes)
                .put("skipped", skipped),
        )

        return null
    }

    fun sha256(file: File): String {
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
