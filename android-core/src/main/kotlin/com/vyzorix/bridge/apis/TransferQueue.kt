package com.vyzorix.bridge.apis

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/**
 * A resumable, content-verified copy between two files on this device.
 *
 * The point is not the copy — it is that a copy which takes minutes on a 2 GB device must
 * survive the process being killed halfway. Each job records how far it got, so the next
 * `run` continues from there instead of starting again, and a finished job carries the
 * SHA-256 of what it produced so a caller can prove the bytes arrived intact.
 *
 * `run` advances one job by at most `maxBytes` per call. That is deliberate: the caller
 * decides how much work happens before the next yield, which is how a large transfer stays
 * inside the resource gate instead of monopolising the device.
 */
internal object TransferQueue {
    private const val CHUNK = 256 * 1024

    /** How much one `run` moves when the caller does not say. */
    private const val DEFAULT_STEP_BYTES = 4 * BridgeLimits.MIB
    private const val MAX_JOBS = 16

    enum class State { PENDING, RUNNING, DONE, FAILED, CANCELLED }

    data class Job(
        val id: String,
        val source: String,
        val target: String,
        val offset: Long,
        val total: Long,
        val sha256: String,
        val state: String,
        val error: String,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("id", id)
                .put("source", source)
                .put("target", target)
                .put("offset", offset)
                .put("total", total)
                .put("progress", if (total > 0) offset * 100 / total else 0)
                .put("sha256", sha256)
                .put("state", state)
                .put("error", error)
    }

    fun dir(context: Context): File = File(context.filesDir, "transfers").apply { mkdirs() }

    fun enqueue(
        context: Context,
        source: File,
        target: File,
    ): Job {
        require(source.isFile) { "${source.path} is not a file" }
        require(source.canonicalPath != target.canonicalPath) {
            "source and target are the same file"
        }

        // Re-enqueueing a pair that is still in flight returns the job that is already
        // running. Minting a second id for the same copy would give a caller two cursors
        // over one file, and each would report progress the other had made.
        findPair(context, source, target)?.let { return it }

        // A target that already holds part of the source is resumed, not restarted, so an
        // interrupted transfer can be re-enqueued safely.
        val offset = if (target.exists()) minOf(target.length(), source.length()) else 0L
        val job =
            Job(
                id = UUID.randomUUID().toString().take(8),
                source = source.path,
                target = target.path,
                offset = offset,
                total = source.length(),
                sha256 = "",
                state = if (offset >= source.length()) State.DONE.name else State.PENDING.name,
                error = "",
            )

        write(context, job)
        prune(context)

        return job
    }

    fun list(context: Context): List<Job> =
        runCatching { dir(context).listFiles()?.sortedBy { it.name }.orEmpty() }
            .getOrDefault(emptyList())
            .mapNotNull { read(it) }

    fun find(
        context: Context,
        id: String,
    ): Job? = read(File(dir(context), "$id.json"))

    /** An unfinished job for the same source and target, if there is one. */
    private fun findPair(
        context: Context,
        source: File,
        target: File,
    ): Job? =
        list(context).firstOrNull {
            it.source == source.path &&
                it.target == target.path &&
                it.state !in setOf(State.DONE.name, State.CANCELLED.name, State.FAILED.name)
        }

    /** Advances one job by at most [maxBytes]; returns the job as it now stands. */
    fun run(
        context: Context,
        id: String,
        maxBytes: Long = DEFAULT_STEP_BYTES,
    ): Job {
        val job = find(context, id) ?: throw IllegalArgumentException("no transfer $id")
        if (job.state == State.DONE.name || job.state == State.CANCELLED.name) return job

        val source = File(job.source)
        val target = File(job.target)
        if (!source.isFile) {
            return write(
                context,
                job.copy(state = State.FAILED.name, error = "source vanished"),
            )
        }

        var moved = 0L
        var offset = job.offset

        runCatching {
            // A target in a directory that does not exist yet is a normal first run, not a
            // failure; creating it here keeps the error path for real errors.
            target.parentFile?.mkdirs()

            RandomAccessFile(source, "r").use { input ->
                RandomAccessFile(target, "rw").use { output ->
                    input.seek(offset)
                    output.seek(offset)

                    val buffer = ByteArray(CHUNK)
                    while (moved < maxBytes) {
                        // Clamped to the remaining budget: reading a whole chunk would
                        // overshoot `maxBytes` by up to 256 KiB and break the promise that
                        // the caller controls how much work happens per call.
                        val want = minOf(buffer.size.toLong(), maxBytes - moved).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        moved += read
                        offset += read
                    }
                    output.fd.sync()
                }
            }
        }.onFailure {
            return write(
                context,
                job.copy(state = State.FAILED.name, error = it.javaClass.simpleName),
            )
        }

        val done = offset >= job.total
        val digest = if (done) sha256(target) else job.sha256

        return write(
            context,
            job.copy(
                offset = offset,
                sha256 = digest,
                state = if (done) State.DONE.name else State.RUNNING.name,
            ),
        )
    }

    /** Marks a job cancelled; false when there is no such job or it already finished. */
    fun cancel(
        context: Context,
        id: String,
    ): Boolean {
        val job = find(context, id) ?: return false

        // A finished copy has nothing to cancel, and relabelling it would hide the hash
        // that proves the bytes arrived.
        if (job.state == State.DONE.name || job.state == State.CANCELLED.name) return false

        write(context, job.copy(state = State.CANCELLED.name))

        return true
    }

    fun delete(
        context: Context,
        id: String,
    ): Boolean {
        val file = File(dir(context), "$id.json")

        return file.parentFile == dir(context) && file.delete()
    }

    private fun write(
        context: Context,
        job: Job,
    ): Job {
        File(dir(context), "${job.id}.json").writeText(job.toJson().toString())

        return job
    }

    private fun read(file: File): Job? {
        if (!file.isFile) return null
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null

        return Job(
            id = json.optString("id"),
            source = json.optString("source"),
            target = json.optString("target"),
            offset = json.optLong("offset"),
            total = json.optLong("total"),
            sha256 = json.optString("sha256"),
            state = json.optString("state"),
            error = json.optString("error"),
        )
    }

    /**
     * Keeps the newest [MAX_JOBS] job records.
     *
     * Iterative, not recursive: the earlier version called itself after a failed delete,
     * and a delete that cannot succeed (a read-only directory, a file held open) turned
     * that into a stack overflow on the device.
     */
    private fun prune(context: Context) {
        var files = dir(context).listFiles()?.sortedBy { it.lastModified() }.orEmpty()

        while (files.size > MAX_JOBS) {
            val oldest = files.firstOrNull() ?: return
            if (!oldest.delete()) return
            files = files.drop(1)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }

        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
