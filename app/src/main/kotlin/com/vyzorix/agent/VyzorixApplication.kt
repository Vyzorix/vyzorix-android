package com.vyzorix.agent

import android.app.Application
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import com.vyzorix.agent.firebase.SignedDeviceApi
import com.vyzorix.agent.firebase.VyzorixFirebase
import com.vyzorix.agent.net.ConnectivityProbe
import com.vyzorix.bridge.apis.AgentDiagnostics
import com.vyzorix.connector.CloudConnectionFactory
import com.vyzorix.connector.cloud.TlsPins
import com.vyzorix.connector.command.PresetHooks
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.runtime.AdbShellProvisioner
import com.vyzorix.service.CloudLinkProvider
import com.vyzorix.service.TerminalShellPolicy
import java.util.concurrent.TimeUnit

/** Timeouts for the on-demand asset downloads, in milliseconds. */
private const val CONNECT_TIMEOUT_MS = 30_000
private const val READ_TIMEOUT_MS = 120_000

/**
 * Installs the cloud connection before anything else runs.
 *
 * The foreground service is started by the system from an `Intent`, so there is no
 * place to inject dependencies into it; `Application.onCreate` always runs first,
 * so the connection is built here and parked where the service can pick it up.
 *
 * The connection is built by `CloudConnectionFactory`, so this module never names
 * OkHttp or the format library — the app depends on the connector, not the other
 * way round.
 *
 * If the build carries no cloud configuration the connection is simply not
 * installed, and the device runs over the bridge alone — a valid state, not an
 * error.
 */
class VyzorixApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        // The accessibility gate runs in its own process so a container/proot crash
        // cannot take the gate (and the accessibility grant) with it. That process
        // needs none of this: no Firebase, no container config, no cloud factory.
        if (isGateProcess()) return

        // The status preset reports the last connectivity probe. The probe needs
        // OkHttp and the build config, so it lives here and the connector asks for
        // the cached answer.
        PresetHooks.installProbe { ConnectivityProbe.lastJson() }

        // Records this process start and any exit reasons the platform kept,
        // so a death that happened while nothing was running is still visible.
        AgentDiagnostics.ensureStarted(this)

        // Firebase, the connectivity probe and the FCM token upload all run off the
        // main thread. Firebase init installs App Check and Analytics and can take
        // seconds on a cold emulator; doing it here blocked the foreground service
        // from reaching startForeground() within the system's 5s window, which ANR'd
        // and killed the agent. The service starts immediately now; App Check is
        // installed before the first signed request, which is the only ordering that
        // matters.
        Thread {
            runCatching { VyzorixFirebase.init(applicationContext) }
                .onFailure { Log.e(TAG, "firebase init failed; push and app check are off", it) }

            runCatching { ConnectivityProbe.probeNow() }
                .onFailure { Log.w(TAG, "startup connectivity probe failed", it) }

            runCatching {
                val token =
                    Tasks.await(
                        FirebaseMessaging.getInstance().token,
                        FCM_TOKEN_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS,
                    )
                if (!SignedDeviceApi(applicationContext).uploadFcmToken(token)) {
                    Log.w(TAG, "startup fcm token upload failed")
                }
            }.onFailure { Log.w(TAG, "could not obtain the fcm token", it) }

            VyzorixFirebase.event("app_open", mapOf("version" to BuildConfig.VERSION_NAME))
        }.apply { name = "vyzorix-startup" }.start()

        // The launcher icon tracks whether the agent is armed. Reconciling it here, at
        // process start, is what makes it survive the moments a one-shot assertion does
        // not: an OTA update resets the component state, and an OEM launcher may not
        // refresh its drawer when the component flips. Without this the icon could
        // "never hide" on a real device even though the switch was on.
        LauncherIcon.reconcile(this)

        // Tell the service whether a terminal may run a plain device shell. Off in a
        // production build: it runs as the app's uid, which the container prevents.
        TerminalShellPolicy.allowUncontainedShell(BuildConfig.ALLOW_UNCONTAINED_SHELL)

        // Park the container config where the service can read it. BuildConfig lives in
        // this module and the service is in :android-core, so the values have to be
        // handed across — the same shape as TerminalShellPolicy above.
        ContainerConfig.install(
            ContainerConfig(
                bundledAbi = BuildConfig.ROOTFS_ABI,
                sha256 = BuildConfig.ROOTFS_SHA256,
                extendedSha256 = BuildConfig.ROOTFS_EXTENDED_SHA256,
                baseUrl = BuildConfig.ROOTFS_BASE_URL,
                // the Vyzorix CLI is bundled when the build has the archive; when it does not,
                // the installer fetches it from the same release and verifies this.
                vyzorixCliSha256 = BuildConfig.VYZORIX_CLI_SHA256,
                // The on-demand runtime assets: gVisor and the docker engine. Both
                // are fetched only when the runtime is switched on, so the APK stays
                // free of ~90 MB most devices never use.
                runscSha256 = BuildConfig.RUNSC_SHA256,
                dockerSha256 = BuildConfig.DOCKER_SHA256,
                // The opt-in container tier (podman + runsc). Empty disables the
                // runsc/docker provisioning path rather than fetching it unverified.
                containerTierSha256 = BuildConfig.CONTAINER_TIER_SHA256,
                // The wireless-debugging client: fetched when the shell tier is on.
                adbSha256 = BuildConfig.ADB_SHA256,
                // A plain URL stream. The rootfs is fetched once, from a release, and
                // the checksum is what makes it trustworthy — an HTTP client would add
                // a dependency without adding a guarantee here.
                // Timeouts matter here: these are tens of megabytes over whatever
                // network the device has, and a stalled stream must fail so the
                // provisioning status can report it rather than hang forever.
                open = { url ->
                    val connection =
                        (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = READ_TIMEOUT_MS
                    connection.inputStream
                },
            ),
        )

        // The trust anchor is compiled in, and the build refuses to produce a release
        // APK without one (see app/build.gradle.kts). A debug build may carry none,
        // which is the deliberate bridge-only mode.
        Log.i(
            TAG,
            "cloud config: baseUrl='${CloudRuntimeConfig.baseUrl(this)}' " +
                "keyLen=${BuildConfig.SERVER_PUBLIC_KEY.length}",
        )

        // One installer instance for both the OTA path and a console-pushed APK, so a
        // pushed APK and an automatic update use the same standing prompt.
        val apkInstaller = AndroidApkInstaller(this)
        // The per-kind placement and the installed-state lookup share one object: the
        // marker `apply` writes is the marker `installed` reads.
        val assetInstaller = AndroidAssetInstaller(this, apkInstaller)

        CloudLinkProvider.installFactory {
            try {
                CloudConnectionFactory.create(
                    context = this,
                    baseUrl = CloudRuntimeConfig.baseUrl(this),
                    serverPublicKeyPem = BuildConfig.SERVER_PUBLIC_KEY,
                    appBuild =
                        CloudConnectionFactory.AppBuild(
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE,
                        ),
                    // The install step needs an Activity and a manifest provider, so it
                    // lives in this module and is handed across the seam.
                    apkInstaller = apkInstaller,
                    // Tier 2 when the wireless-debugging shell is ready; root is
                    // detected by the platform and stays tier 3.
                    tierHint = AdbShellProvisioner.tierHint(this),
                    // Console-driven assets: download via the same UpdateClient, place
                    // per kind here, and skip a healthy copy that already matches.
                    assetInstall =
                        CloudConnectionFactory.AssetInstallSeam(assetInstaller, assetInstaller),
                    // Empty in a build with no pins; the signing key still
                    // authenticates commands, this protects the transport.
                    tlsPins = TlsPins.parse(BuildConfig.TLS_PINS),
                )
            } catch (t: Throwable) {
                // A *malformed* anchor lands here, not the empty-anchor case (that
                // returns null above). It is a fault, not a mode: the device has an
                // anchor it cannot use, so it must not run half-configured. Log it
                // loudly and stay bridge-only rather than pretend the cloud works.
                Log.e(TAG, "cloud anchor is unusable; running bridge-only", t)

                null
            }
        }

        Log.i(TAG, "cloud connection factory installed")
    }

    private fun isGateProcess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && getProcessName().endsWith(GATE_PROCESS)

    private companion object {
        const val TAG = "VyzorixApplication"
        const val FCM_TOKEN_TIMEOUT_SECONDS = 15L
        const val GATE_PROCESS = ":gate"
    }
}
