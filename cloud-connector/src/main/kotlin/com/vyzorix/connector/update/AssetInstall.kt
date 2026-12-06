package com.vyzorix.connector.update

import java.io.File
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
)

/**
 * Where an install is.
 *
 * The stages are the ones a user needs to see, in the order they happen: the
 * download, the verification, the extraction/placement, and the outcome. `PAUSED`
 * and `FAILED` are not terminal — both carry the reason, and both are resumable
 * because the staged bytes are kept and the checksum is the guarantee.
 */
enum class AssetInstallStage {
    QUEUED,

    /** Asking the device what it already has, before any bytes move. */
    CHECKING,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,

    /** Already installed, healthy, and the same bytes: nothing was downloaded. */
    SKIPPED,
    FAILED,
    PAUSED,
}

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
        get() = stage == AssetInstallStage.FAILED || stage == AssetInstallStage.PAUSED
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
    @Volatile
    private var current: AssetInstallRequest? = null

    @Volatile
    private var cancelled = false

    @Volatile
    private var state: AssetInstallState? = null

    /** The install in flight or last finished, for a UI that attaches late. */
    fun state(): AssetInstallState? = state

    /** Starts [request], or returns false when an install is already running. */
    fun start(request: AssetInstallRequest): Boolean {
        synchronized(this) {
            if (current != null) return false

            current = request
            cancelled = false
        }

        emit(request, AssetInstallStage.QUEUED)
        executor.execute { run(request) }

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
        executor.execute { run(request) }

        return true
    }

    /** Asks the running install to stop at the next checkpoint. */
    fun pause() {
        cancelled = true
    }

    private fun run(request: AssetInstallRequest) {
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
                emit(request, AssetInstallStage.SKIPPED, 100, detail)
                synchronized(this) { current = null }

                return
            }

            val staged = File(stagingDir, request.name)
            val downloaded =
                downloader.download(
                    request,
                    staged,
                    { percent -> emit(request, AssetInstallStage.DOWNLOADING, percent) },
                    { cancelled },
                )

            if (cancelled) {
                finish(request, AssetInstallStage.PAUSED, detail = "paused before install")

                return
            }

            emit(request, AssetInstallStage.VERIFYING, 100)
            emit(request, AssetInstallStage.EXTRACTING, 100, "placing ${request.kind}")
            applier.apply(downloaded, request)
            onInstalled(request)
            finish(request, AssetInstallStage.READY, detail = "installed")
        } catch (t: Throwable) {
            val reason = t.message ?: t::class.java.simpleName
            val stage = if (cancelled) AssetInstallStage.PAUSED else AssetInstallStage.FAILED
            finish(request, stage, detail = reason)
        }
    }

    private fun finish(
        request: AssetInstallRequest,
        stage: AssetInstallStage,
        detail: String,
    ) {
        emit(request, stage, if (stage == AssetInstallStage.READY) 100 else 0, detail)
        synchronized(this) { current = null }
    }

    private fun emit(
        request: AssetInstallRequest,
        stage: AssetInstallStage,
        percent: Int = 0,
        detail: String = "",
    ) {
        val next = AssetInstallState(request, stage, percent, detail)
        state = next
        onState(next)
    }
}
