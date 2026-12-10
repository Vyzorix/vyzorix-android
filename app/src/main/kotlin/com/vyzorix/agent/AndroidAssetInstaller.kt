package com.vyzorix.agent

import android.content.Context
import android.util.Log
import com.vyzorix.connector.update.ApkInstaller
import com.vyzorix.connector.update.AssetApplier
import com.vyzorix.connector.update.AssetInstallRequest
import com.vyzorix.connector.update.InstalledAsset
import com.vyzorix.connector.update.InstalledAssetLookup
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.RootfsInstaller
import com.vyzorix.container.TarGz
import com.vyzorix.container.VyzorixCliInstaller
import com.vyzorix.container.runtime.AdbShellInstaller
import com.vyzorix.container.runtime.ContainerTier
import com.vyzorix.container.runtime.RuntimeAssetsInstaller
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Places a console-pushed asset on this device, and answers what is already there.
 *
 * The two halves belong together because they must agree: [apply] writes the marker
 * that [installed] reads, so "present" means "this exact archive was placed and its
 * binaries run". A marker alone would not be enough — a rootfs replacement deletes the
 * files and leaves the marker — so each kind also probes what it produced.
 *
 * ## Where each kind goes
 *
 * | kind | target |
 * |---|---|
 * | `cli`, `builder`, `adb` | the overlay's `usr-local` (bound at `/usr/local`) |
 * | `rootfs-core`, `rootfs-extended`, `docker`, `runsc`, `vfd` | the rootfs |
 * | `apk` | the system package installer |
 *
 * The split is not arbitrary: the overlay survives a rootfs replacement, which is why
 * the CLI, the builder and the adb client live there. The runtime pieces are part of
 * the container tree and are replaced with it.
 */
class AndroidAssetInstaller(
    private val context: Context,
    private val apkInstaller: ApkInstaller,
) : AssetApplier,
    InstalledAssetLookup {
    override fun apply(
        file: File,
        request: AssetInstallRequest,
    ) {
        val target =
            request.target.ifEmpty {
                if (request.kind == KIND_APK) TARGET_APP else TARGET_CONTAINER
            }
        when (target) {
            TARGET_APP -> installApk(file, request)
            TARGET_CONTAINER ->
                when {
                    request.kind == KIND_CONTAINER_TIER -> installContainerTier(file, request)
                    request.kind in OVERLAY_KINDS -> extract(file, overlayTarget(), request)
                    else -> extract(file, ProotLauncher.rootfs(context), request)
                }
            else -> throw IOException("unknown install target: $target")
        }
    }

    override fun installed(kind: String): InstalledAsset? {
        markerAsset(kind)?.let { return it }

        return when (kind) {
            KIND_APK -> null
            KIND_CLI, KIND_BUILDER ->
                healthyOnly(kind, ProotLauncher.hasSupervisor(context))
            KIND_ROOTFS_CORE ->
                configured(
                    kind,
                    ContainerConfig.get()?.sha256.orEmpty(),
                    ProotLauncher.isReady(context),
                )
            KIND_ROOTFS_EXTENDED ->
                configured(
                    kind,
                    ContainerConfig.get()?.extendedSha256.orEmpty(),
                    RootfsInstaller.extendedMarker(context).isFile,
                )
            KIND_ADB ->
                runtimeAsset(kind, AdbShellInstaller.MARKER, adbBinary().canExecute())
            KIND_DOCKER ->
                runtimeAsset(
                    kind,
                    RuntimeAssetsInstaller.DOCKER_MARKER,
                    dockerBinary().canExecute() && podmanBinary().canExecute(),
                )
            KIND_RUNSC ->
                runtimeAsset(
                    kind,
                    RuntimeAssetsInstaller.RUNSC_MARKER,
                    runscBinary().canExecute(),
                )
            KIND_CONTAINER_TIER ->
                healthyOnly(kind, ContainerTier.isInstalled(context))
            else -> null
        }
    }

    /**
     * Installs the opt-in container tier (Debian + podman + runsc) into its own tree.
     *
     * The tier is a separate rootfs, not an addition to the core one, so it cannot go
     * through [extract]: [ContainerTier.install] verifies the archive, extracts it,
     * writes the DNS/containers config and only then writes the marker.
     */
    private fun installContainerTier(
        file: File,
        request: AssetInstallRequest,
    ) {
        if (request.sha256.isEmpty()) {
            throw IOException("refusing to install the container tier with no checksum")
        }

        FileInputStream(file).use { ContainerTier.install(context, it, request.sha256) }
        writeMarker(request)

        Log.i(TAG, "installed the container tier into ${ContainerTier.root(context).absolutePath}")
    }

    private fun installApk(
        file: File,
        request: AssetInstallRequest,
    ) {
        val version = request.version.ifBlank { request.name }
        if (!apkInstaller.install(file, version)) {
            throw IOException("the package installer could not be opened")
        }
        // No marker: an APK is not installed until the user confirms, and the OTA flow
        // already tracks the offered build. Claiming it here would be a lie.
    }

    private fun extract(
        file: File,
        target: File,
        request: AssetInstallRequest,
    ) {
        if (!target.isDirectory && !target.mkdirs()) {
            throw IOException("could not create ${target.absolutePath}")
        }

        FileInputStream(file).use { TarGz.extract(it, target, request.sha256) }
        verifyPlaced(request.kind)
        writeMarker(request)

        Log.i(TAG, "installed ${request.kind} ${request.name} into ${target.absolutePath}")
    }

    /** Throws when the archive extracted but the thing it should provide is not runnable. */
    private fun verifyPlaced(kind: String) {
        val ok =
            when (kind) {
                KIND_CLI, KIND_BUILDER -> ProotLauncher.hasSupervisor(context)
                KIND_ADB -> adbBinary().canExecute()
                KIND_DOCKER -> dockerBinary().canExecute() && podmanBinary().canExecute()
                KIND_RUNSC -> runscBinary().canExecute()
                KIND_CONTAINER_TIER -> ContainerTier.isInstalled(context)
                KIND_ROOTFS_CORE, KIND_ROOTFS_EXTENDED -> ProotLauncher.isReady(context)
                // An unknown kind still has a marker; there is no binary to probe.
                else -> true
            }
        if (!ok) {
            throw IOException("$kind is missing or not executable after extracting the archive")
        }
    }

    /** A healthy copy of an asset this device placed itself. */
    private fun markerAsset(kind: String): InstalledAsset? {
        val marker = marker(kind)
        if (!marker.isFile) return null

        val lines = marker.readText().lines()
        val sha = lines.getOrNull(0).orEmpty().trim()
        if (sha.isEmpty()) return null

        return InstalledAsset(
            kind = kind,
            name =
                lines
                    .getOrNull(2)
                    .orEmpty()
                    .trim()
                    .ifEmpty { kind },
            version =
                lines
                    .getOrNull(1)
                    .orEmpty()
                    .trim(),
            sha256 = sha,
            healthy = isHealthy(kind),
        )
    }

    /** A kind the boot path installed, whose checksum is known from the build config. */
    private fun configured(
        kind: String,
        sha256: String,
        healthy: Boolean,
    ): InstalledAsset? {
        if (!healthy) return null

        return InstalledAsset(kind, kind, "", sha256, true)
    }

    /** A kind the boot path installed with an `abi:sha256` marker. */
    private fun runtimeAsset(
        kind: String,
        markerName: String,
        healthy: Boolean,
    ): InstalledAsset? {
        if (!healthy) return null

        val marker = File(context.filesDir, markerName)
        val recorded = if (marker.isFile) marker.readText().trim() else ""
        val sha = recorded.substringAfter(':', "")

        return InstalledAsset(kind, kind, "", sha, true)
    }

    private fun healthyOnly(
        kind: String,
        healthy: Boolean,
    ): InstalledAsset? = if (healthy) InstalledAsset(kind, kind, "", "", true) else null

    private fun isHealthy(kind: String): Boolean =
        when (kind) {
            KIND_CLI, KIND_BUILDER -> ProotLauncher.hasSupervisor(context)
            KIND_ADB -> adbBinary().canExecute()
            KIND_DOCKER -> dockerBinary().canExecute() && podmanBinary().canExecute()
            KIND_RUNSC -> runscBinary().canExecute()
            KIND_CONTAINER_TIER -> ContainerTier.isInstalled(context)
            KIND_ROOTFS_CORE -> ProotLauncher.isReady(context)
            KIND_ROOTFS_EXTENDED -> RootfsInstaller.extendedMarker(context).isFile
            else -> true
        }

    private fun writeMarker(request: AssetInstallRequest) {
        marker(request.kind).writeText(
            "${request.sha256}\n${request.version}\n${request.name}\n",
        )
    }

    private fun marker(kind: String): File =
        File(context.filesDir, "asset-${kind.replace(NON_MARKER_CHARS, "_")}.installed")

    private fun overlayTarget(): File =
        File(ProotLauncher.overlay(context), VyzorixCliInstaller.OVERLAY_SUB_DIR)

    private fun adbBinary(): File = File(overlayTarget(), AdbShellInstaller.ADB_BIN_IN_CONTAINER)

    private fun dockerBinary(): File =
        File(ProotLauncher.rootfs(context), RuntimeAssetsInstaller.DOCKER_PATH)

    private fun podmanBinary(): File =
        File(ProotLauncher.rootfs(context), RuntimeAssetsInstaller.PODMAN_PATH)

    private fun runscBinary(): File =
        File(ProotLauncher.rootfs(context), RuntimeAssetsInstaller.RUNSC_PATH)

    private companion object {
        const val TAG = "AndroidAssetInstaller"

        const val KIND_APK = "apk"
        const val KIND_CLI = "cli"
        const val KIND_ADB = "adb"
        const val KIND_DOCKER = "docker"
        const val KIND_RUNSC = "runsc"
        const val KIND_CONTAINER_TIER = "container-tier"
        const val KIND_ROOTFS_CORE = "rootfs-core"
        const val KIND_ROOTFS_EXTENDED = "rootfs-extended"
        const val KIND_BUILDER = "builder"

        val OVERLAY_KINDS = setOf(KIND_CLI, KIND_BUILDER, KIND_ADB)

        /** The explicit target the server sends: the package installer or the container. */
        const val TARGET_APP = "app"
        const val TARGET_CONTAINER = "container"

        /** A kind is part of a file name here, so anything else is folded to `_`. */
        val NON_MARKER_CHARS = Regex("[^A-Za-z0-9_-]")
    }
}
