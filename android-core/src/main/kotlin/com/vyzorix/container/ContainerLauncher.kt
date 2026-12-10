package com.vyzorix.container

import android.content.Context
import com.vyzorix.capability.PtyRequest
import com.vyzorix.container.runtime.ContainerRuntime
import com.vyzorix.container.runtime.ContainerTier
import com.vyzorix.container.runtime.ProcessVersionProbe
import com.vyzorix.container.runtime.RunscLauncher
import com.vyzorix.container.runtime.RuntimeAvailability
import com.vyzorix.container.runtime.RuntimeProbe
import com.vyzorix.container.runtime.RuntimeSettings
import com.vyzorix.container.runtime.RuntimeSettingsStore
import com.vyzorix.container.runtime.VersionProbe
import java.io.File

/**
 * Chooses the runtime and hands back the request to run.
 *
 * The one place that knows both launchers, so neither has to know about the other and
 * the service keeps calling a single entry point.
 *
 * ## The fallback is deliberate, and it is reported
 *
 * A device can be *configured* for `runsc` and still be unable to run it: the binary
 * was never fetched, or the kernel has user namespaces off. The shell then opens on
 * proot rather than not opening at all — a container that works is worth more than a
 * setting that is honoured exactly.
 *
 * What must not happen is the fallback being silent. [State.effective] and
 * [State.fellBack] exist so the API can say "you asked for runsc and you are getting
 * proot, because …", which is the difference between a degraded device and a
 * mysterious one.
 */
object ContainerLauncher {
    /** What the container is configured to do, and what it will actually do. */
    data class State(
        val settings: RuntimeSettings,
        val availability: RuntimeAvailability,
        /** The runtime a shell would start on right now. */
        val effective: ContainerRuntime,
    ) {
        /** True when docker will actually start, which needs both the flag and the runtime. */
        val dockerActive: Boolean get() = settings.docker && effective.supportsDocker

        /** True when the configured runtime could not be used. */
        val fellBack: Boolean get() = settings.runtime != effective
    }

    fun state(
        context: Context,
        store: RuntimeSettingsStore = RuntimeSettingsStore.forContext(context),
        probe: VersionProbe = ProcessVersionProbe,
    ): State {
        val settings = store.read()
        val availability = RuntimeProbe.check(context, probe)
        val effective =
            if (settings.runtime == ContainerRuntime.RUNSC && !availability.available) {
                ContainerRuntime.PROOT
            } else {
                settings.runtime
            }

        return State(settings, availability, effective)
    }

    /**
     * The rootfs both the supervisor and the shell must use for the effective runtime.
     *
     * The core tree is the bundled fallback; the container tier is a separate Debian
     * tree carrying docker/podman/runsc. Using one of them for both processes is what
     * keeps the file manager and the shell on the same filesystem.
     */
    fun rootfs(context: Context): File =
        rootfsFor(context, state(context).effective, ContainerTier.isInstalled(context))

    internal fun rootfsFor(
        context: Context,
        effective: ContainerRuntime,
        tierInstalled: Boolean,
    ): File =
        if (effective == ContainerRuntime.RUNSC && tierInstalled) {
            ContainerTier.root(context)
        } else {
            ProotLauncher.rootfs(context)
        }

    /** True when the pinned rootfs carries tmux. */
    fun hasTmux(
        context: Context,
        rootfs: File = rootfs(context),
    ): Boolean = ProotLauncher.hasTmux(context, rootfs)

    /**
     * The request to open a login shell on the rootfs the service pinned.
     *
     * The rootfs is passed in rather than re-derived: the supervisor chose one at
     * service start, and the shell must use the same one for the file manager and the
     * shell to agree. A runtime change takes effect on the next service start
     * (`restartRequired`).
     *
     * `docker` comes from the stored setting, not [State.dockerActive], so a shell on
     * the proot rootfs never tries to start an engine that cannot run there.
     */
    fun loginShellRequest(
        context: Context,
        token: String,
        tmuxSession: String? = null,
        identityJson: String? = null,
        rootfs: File = rootfs(context),
        store: RuntimeSettingsStore = RuntimeSettingsStore.forContext(context),
    ): PtyRequest {
        val tierRoot = ContainerTier.root(context)
        val useRunsc =
            rootfs.absolutePath == tierRoot.absolutePath && ContainerTier.isInstalled(context)

        if (useRunsc) {
            ContainerTier.configure(tierRoot, ProotLauncher.dnsServerAddresses(context))

            return RunscLauncher.loginShellRequest(
                context = context,
                token = token,
                tmuxSession = tmuxSession,
                identityJson = identityJson,
                docker = store.read().docker,
            )
        }

        return ProotLauncher.loginShellRequest(
            context = context,
            token = token,
            tmuxSession = tmuxSession,
            identityJson = identityJson,
            rootfsDir =
                if (rootfs.absolutePath == tierRoot.absolutePath) {
                    ProotLauncher.rootfs(context)
                } else {
                    rootfs
                },
        )
    }
}
