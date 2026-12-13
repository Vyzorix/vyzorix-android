package com.vyzorix.service

import android.content.Context
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.RootfsInstaller
import com.vyzorix.container.VyzorixCliInstaller

/**
 * Installs the container's userspace, whoever needs it first.
 *
 * ## Why this is not just `RootfsInstaller`
 *
 * `RootfsInstaller` needs the build's values — which ABI is bundled, the checksum,
 * where to fetch from — and those arrive through [ContainerConfig] because `BuildConfig`
 * belongs to `:app` and a library cannot read it. This object is the one place that
 * pairs the two, so a caller does not have to know the pairing.
 *
 * ## Why it exists at all
 *
 * The service used to be the only thing that could install the rootfs, because the
 * installer was a private field on it. That made the container untestable without
 * service lifecycle timing, and made the install unreachable from anywhere else — a
 * second caller would have had to duplicate the wiring or reach into the service.
 * It is a small, idempotent operation; it belongs somewhere both can call.
 *
 * Idempotent and cheap when already installed: the first thing it does is ask
 * [com.vyzorix.container.ProotLauncher.isReady], which is three filesystem checks.
 */
object RootfsBootstrap {
    /**
     * Ensures the container's userspace is installed. Returns whether it is ready
     * afterwards.
     *
     * Safe to call from anywhere, on any thread — it does blocking I/O, so not the
     * main thread. The service calls it from its start thread; a test calls it
     * directly.
     */
    fun ensureInstalled(context: Context): Boolean {
        val config = ContainerConfig.get()

        val installer =
            RootfsInstaller(
                context = context,
                // No config installed is a valid state: no bundled asset is found and
                // no fallback is configured, so the install reports false and the
                // device runs bridge-only.
                expectedSha256 = config?.sha256.orEmpty(),
                download = config?.open,
                baseUrl = config?.baseUrl.orEmpty(),
                abi = config?.bundledAbi.orEmpty(),
            )

        return installer.ensureInstalled()
    }

    /**
     * Ensures the optional extended tier is installed. Returns whether it is present.
     *
     * Separate from [ensureInstalled] because it is optional: the core tier gates the
     * container and a failure leaves the device bridge-only, while the extended tier is
     * fetched on demand and a failure is only logged. See
     * [RootfsInstaller.ensureExtended].
     *
     * Blocking I/O, so not the main thread.
     */
    fun ensureExtended(context: Context): Boolean {
        val config = ContainerConfig.get()

        val installer =
            RootfsInstaller(
                context = context,
                expectedSha256 = config?.sha256.orEmpty(),
                download = config?.open,
                baseUrl = config?.baseUrl.orEmpty(),
                abi = config?.bundledAbi.orEmpty(),
                extendedSha256 = config?.extendedSha256.orEmpty(),
            )

        return installer.ensureExtended()
    }

    /**
     * Ensures the the Vyzorix CLI container binaries are installed. Returns whether the
     * supervisor is present afterwards.
     *
     * Idempotent and cheap when already installed: the first thing it does is a
     * marker check. Blocking I/O on a first install, so not the main thread.
     */
    fun ensureVyzorixCli(context: Context): Boolean {
        val config = ContainerConfig.get()

        val installer =
            VyzorixCliInstaller(
                context = context,
                // The bundled asset when the build has it; the release otherwise. The
                // checksum is required for the download path — a fetched archive has no APK
                // signature over it, so an unverified one is refused.
                download = config?.open,
                baseUrl = config?.baseUrl.orEmpty(),
                abi = config?.bundledAbi.orEmpty(),
                expectedSha256 = config?.vyzorixCliSha256.orEmpty(),
            )

        // The marker, not the supervisor's presence, is what says "this build is
        // installed". Checking only for the binary meant a device kept the first CLI it
        // ever installed: the fs API added later never arrived, and every filesystem
        // call failed on the device with "op 'fs.list' requires a name".
        if (installer.isInstalled()) {
            return true
        }

        // A supervisor from an older build is replaced when this build can install one.
        // When it cannot (no bundled archive and no checksum), keep what is there rather
        // than reporting the device unconfigured.
        if (ProotLauncher.hasSupervisor(context) && !installer.canInstall()) {
            return true
        }

        val installed = installer.ensureInstalled()
        // An upgrade that failed (a missing release asset, a bad checksum) must not
        // turn a working device into an unconfigured one: keep the supervisor it had.
        if (!installed && ProotLauncher.hasSupervisor(context)) {
            return true
        }

        return installed
    }
}
