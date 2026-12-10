package com.vyzorix.connector.update

import android.util.Log
import com.vyzorix.service.AssetInstallStage
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

/**
 * One asset the console asked this device to install.
 *
 * It is deliberately the same shape as an OTA: a name, a URL, a SHA-256 and a size.
 * The download, the resume and the verification are the code the APK path already
 * uses; only [kind] decides what happens after the bytes are on disk.
 */
data class AssetInstallRequest(
    /** `apk`, `cli`, `adb`, `docker`, `runsc`, `rootfs-core`, `rootfs-extended`, `builder`. */
    val kind: String,
    /** The asset's file name, used for the staged file and in the notification. */
    val name: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long = 0,
    val arch: String = "",
    /** The release the asset came from, for the notification and the log. */
    val version: String = "",
    /**
     * Where the asset belongs: `container` or `app`. The server sends it explicitly;
     * an older server that omits it falls back to the kind.
     */
    val target: String = "",
)

/** The stage plus the numbers a progress bar and a status line need. */
data class AssetInstallState(
    val request: AssetInstallRequest,
    val stage: AssetInstallStage,
    /** 0–100 while downloading, -1 when the size is unknown, 100 otherwise. */
    val percent: Int = 0,
    /** Human-readable detail: the failure reason, or what is being extracted. */
    val detail: String = "",
) {
    /** A failed or paused install can be started again without a new request. */
    val resumable: Boolean
        get() = stage.resumable
}

/**
 * An asset already present on this device.
 *
 * [healthy] is the important field: a file that is on disk but does not verify (a
 * half-written rootfs, a truncated CLI) is *not* installed, and the runner re-downloads
 * it. "Present" alone would leave a broken container in place forever.
 */
data class InstalledAsset(
    val kind: String,
    val name: String,
    val version: String,
    val sha256: String,
    val healthy: Boolean,
)

/** Reports what the device already has for a kind. Implemented by the app module. */
fun interface InstalledAssetLookup {
    fun installed(kind: String): InstalledAsset?
}

/** Downloads and verifies one asset. Implemented by [UpdateClient]. */
fun interface AssetDownloader {
    fun download(
        request: AssetInstallRequest,
        destination: File,
        onProgress: (percent: Int) -> Unit,
        cancelled: () -> Boolean,
    ): File
}

/** Puts a verified asset where it belongs. Implemented by the app module per kind. */
fun interface AssetApplier {
    /** Throws when the asset cannot be placed; the message is shown to the user. */
    fun apply(
        file: File,
        request: AssetInstallRequest,
    )
}

/**
 * Runs one asset install: download, verify, place — reporting every stage.
 *
 * The APK update path is the model. A download that dies is resumed from the bytes
 * already on disk, and the checksum is what makes that safe; a failure keeps the
 * staged file so "resume" does not pay for the download again.
 *
 * The work runs on [executor] so the caller (a socket thread) never blocks. Only one
 * install runs at a time: a second [start] is refused rather than queued, because two
 * installs racing over the same container is not a state this device can be in.
 */
class AssetInstallRunner(
    private val downloader: AssetDownloader,
    private val applier: AssetApplier,
    /** What is already on the device; a healthy match skips the download entirely. */
    private val installed: InstalledAssetLookup,
    private val stagingDir: File,
    private val executor: Executor,
    private val onState: (AssetInstallState) -> Unit,
    /** Called after a successful place, so the device can record and report it. */
    private val onInstalled: (AssetInstallRequest) -> Unit = {},
) {
    /** The install in flight, or null when idle. Guarded by `this`. */
    private var current: AssetInstallRequest? = null

    @Volatile
    private var cancelled = false

    /** The install in flight or last finished, for a UI that attaches late. */
    private var state: AssetInstallState? = null

    /** The install in flight or last finished, for a UI that attaches late. */
    fun state(): AssetInstallState? = synchronized(this) { state }

    /** Starts [request], or returns false when an install is already running. */
    fun start(request: AssetInstallRequest): Boolean {
        synchronized(this) {
            if (current != null) return false

            current = request
            cancelled = false
        }

        emit(request, AssetInstallStage.QUEUED)
        dispatch(request)

        return true
    }

    /** Continues the last failed or paused install, reusing the staged bytes. */
    fun resume(): Boolean {
        val request =
            synchronized(this) {
                val previous = state
                if (previous == null || !previous.resumable || current != null) return false

                current = previous.request
                cancelled = false
                previous.request
            }

        emit(request, AssetInstallStage.QUEUED)
        dispatch(request)

        return true
    }

    /** Asks the running install to stop at the next checkpoint. */
    fun pause() {
        cancelled = true
    }

    private fun dispatch(request: AssetInstallRequest) {
        try {
            executor.execute { run(request) }
        } catch (e: RuntimeException) {
            // A rejected executor must not leave `current` set, or the runner is stuck
            // refusing every later install with "already running".
            Log.w(TAG, "could not start the install thread: ${e.message}")
            finish(request, AssetInstallStage.FAILED, percent = -1, detail = "no worker available")
        }
    }

    private fun run(request: AssetInstallRequest) {
        var percent = -1

        try {
            // The device's own state decides whether there is anything to do: a healthy
            // copy of exactly these bytes is not downloaded again. Only a missing,
            // broken or different asset is an install.
            emit(request, AssetInstallStage.CHECKING)
            val present = installed.installed(request.kind)
            val sameBytes =
                present != null && present.sha256.equals(request.sha256, ignoreCase = true)
            if (present != null && present.healthy && sameBytes) {
                val detail = "already installed: ${present.name} ${present.version}".trim()
                finish(request, AssetInstallStage.SKIPPED, 100, detail)

                return
            }

            stagingDir.mkdirs()
            val staged = stagedFile(request.name)

            // An unknown size shows an indeterminate bar until the response headers
            // arrive; starting at 0 would claim a determinate progress that is not there.
            emit(request, AssetInstallStage.DOWNLOADING, -1)
            val downloaded =
                downloader.download(
                    request,
                    staged,
                    { value ->
                        percent = value
                        emit(request, AssetInstallStage.DOWNLOADING, value)
                    },
                    { cancelled },
                )

            if (cancelled) {
                finish(request, AssetInstallStage.PAUSED, percent, "paused before install")

                return
            }

            emit(request, AssetInstallStage.VERIFYING, 100)
            emit(request, AssetInstallStage.EXTRACTING, 100, "placing ${request.kind}")
            // Placing a large asset (the container tier especially) can take minutes.
            // The server's live progress entry is swept after two minutes of silence,
            // so without a heartbeat a long extraction looks like it stopped at 100%.
            val stopHeartbeat = startHeartbeat(request)
            try {
                applier.apply(downloaded, request)
            } finally {
                stopHeartbeat()
            }
            notifyInstalled(request)
            finish(request, AssetInstallStage.READY, 100, "installed")
        } catch (t: Throwable) {
            val reason = t.message ?: t::class.java.simpleName
            val stage = if (cancelled) AssetInstallStage.PAUSED else AssetInstallStage.FAILED
            finish(request, stage, percent, reason)
        }
    }

    /**
     * The staged file for [name], with any directory part removed.
     *
     * The name arrives from the server, and a name of `../../files/x` would otherwise
     * write outside the staging directory. Only the basename is used, and `.`/`..` are
     * refused rather than normalised, because either is an archive we did not expect.
     */
    private fun stagedFile(name: String): File {
        val base = File(name).name
        if (base.isEmpty() || base == "." || base == "..") {
            throw IOException("invalid asset name: '$name'")
        }

        return File(stagingDir, base)
    }

    private fun finish(
        request: AssetInstallRequest,
        stage: AssetInstallStage,
        percent: Int,
        detail: String,
    ) {
        val next = AssetInstallState(request, stage, percent, detail)
        synchronized(this) {
            state = next
            current = null
        }
        deliver(next)
    }

    private fun emit(
        request: AssetInstallRequest,
        stage: AssetInstallStage,
        percent: Int = 0,
        detail: String = "",
    ) {
        val next = AssetInstallState(request, stage, percent, detail)
        synchronized(this) { state = next }
        deliver(next)
    }

    private fun deliver(next: AssetInstallState) {
        // The notification is the caller's; a failed post must not fail the install.
        runCatching { onState(next) }.onFailure {
            Log.w(TAG, "install state callback failed: ${it.message}")
        }
    }

    /** Emits an EXTRACTING heartbeat until the returned stop function is called. */
    private fun startHeartbeat(request: AssetInstallRequest): () -> Unit {
        val stopped =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val thread =
            Thread({
                while (!stopped.get()) {
                    try {
                        Thread.sleep(HEARTBEAT_MS)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                    if (!stopped.get()) {
                        emit(request, AssetInstallStage.EXTRACTING, 100, "placing ${request.kind}")
                    }
                }
            }, "vyzorix-asset-heartbeat").apply {
                isDaemon = true
                start()
            }

        return {
            stopped.set(true)
            thread.interrupt()
        }
    }

    private fun notifyInstalled(request: AssetInstallRequest) {
        runCatching { onInstalled(request) }.onFailure {
            Log.w(TAG, "installed callback failed: ${it.message}")
        }
    }

    private companion object {
        const val TAG = "AssetInstallRunner"

        /** How often to re-announce EXTRACTING while a large asset is placed. */
        const val HEARTBEAT_MS = 20_000L
    }
}
