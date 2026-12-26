package com.vyzorix.connector

import com.vyzorix.connector.cloud.TlsPins

import android.content.Context
import android.os.Build
import com.vyzorix.bridge.apis.AdbShellTier
import com.vyzorix.bridge.apis.ShellTierHolder
import com.vyzorix.capability.PtyBroker
import com.vyzorix.connector.cloud.DeviceRequestSigner
import com.vyzorix.connector.cloud.DeviceWsClient
import com.vyzorix.connector.cloud.EnrollmentClient
import com.vyzorix.connector.cloud.NetworkMonitor
import com.vyzorix.connector.command.AppCommands
import com.vyzorix.connector.command.AppControlClient
import com.vyzorix.connector.command.AssetInstallCommand
import com.vyzorix.connector.command.AssetInstallHandler
import com.vyzorix.connector.command.CommandDispatcher
import com.vyzorix.connector.command.CommandExecutor
import com.vyzorix.connector.command.DeviceRedactor
import com.vyzorix.connector.command.DockerCommands
import com.vyzorix.connector.command.LogsFetchCommand
import com.vyzorix.connector.command.PresetCommands
import com.vyzorix.connector.command.ShellCommands
import com.vyzorix.connector.command.ShellExecExecutor
import com.vyzorix.connector.command.UsbAttachCommand
import com.vyzorix.connector.command.UsbDetachCommand
import com.vyzorix.connector.config.ConfigStore
import com.vyzorix.connector.config.ConfigVerifier
import com.vyzorix.connector.config.PinnedServerKeys
import com.vyzorix.connector.deploy.AppRegistryWriter
import com.vyzorix.connector.deploy.ArtifactFetcher
import com.vyzorix.connector.deploy.ControlSocketSupervisor
import com.vyzorix.connector.deploy.DeployApplier
import com.vyzorix.connector.deploy.FileExposeTokens
import com.vyzorix.connector.deploy.InstalledStateTarget
import com.vyzorix.connector.identity.DeviceSigner
import com.vyzorix.connector.identity.DeviceUuidStore
import com.vyzorix.connector.identity.KeystoreDeviceIdentity
import com.vyzorix.connector.local.LocalAuditQueue
import com.vyzorix.connector.local.LocalAuditReporter
import com.vyzorix.connector.local.LocalRevocationClient
import com.vyzorix.connector.secret.HttpSecretTransport
import com.vyzorix.connector.secret.SecretKey
import com.vyzorix.connector.secret.SecretStore
import com.vyzorix.connector.telemetry.DeviceTelemetrySource
import com.vyzorix.connector.update.ApkInstaller
import com.vyzorix.connector.update.AssetApplier
import com.vyzorix.connector.update.AssetDownloader
import com.vyzorix.connector.update.AssetInstallRunner
import com.vyzorix.connector.update.AssetStateReporter
import com.vyzorix.connector.update.InstalledAssetLookup
import com.vyzorix.connector.update.UpdateChecker
import com.vyzorix.connector.update.UpdateClient
import com.vyzorix.container.PtyContainerExec
import com.vyzorix.container.runtime.AdbShellProvisioner
import com.vyzorix.service.AssetInstallNotification
import com.vyzorix.service.AssetInstallStage
import com.vyzorix.service.DeviceNotification
import com.vyzorix.service.UpdateMarker
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import okhttp3.OkHttpClient

/**
 * Builds a [CloudConnection] from a URL and the pinned server key.
 *
 * This lives in the connector, not the app, so the app does not need OkHttp or the
 * format library on its classpath — it names only this factory and the
 * [com.vyzorix.service.CloudLink] it returns. That keeps the dependency direction
 * one-way: app -> connector -> core, with core unaware of both.
 */
object CloudConnectionFactory {
    /**
     * Builds the connection, or null when there is no cloud configuration.
     *
     * A null return is a deliberate state: a build with no cloud runs over the bridge
     * alone. It happens only when the base URL or the pinned key is *empty* — not
     * when they are malformed. An anchor that will not parse throws
     * [PinnedKeyError], because a device that cannot verify what the server sends
     * must not present itself as configured; the caller decides how loud to be.
     */
    fun create(
        context: Context,
        baseUrl: String,
        serverPublicKeyPem: String,
        /** The APK's version name and code; the update check compares the code. */
        appBuild: AppBuild,
        /** The install step. Supplied by the app: it needs an Activity and a provider. */
        apkInstaller: ApkInstaller,
        tierHint: Int = 0,
        /**
         * The app-supplied half of console-driven installs: where a verified asset is
         * placed, and what is already on the device. Null keeps `ASSET_INSTALL`
         * unregistered, so an unwired build refuses it rather than accepting and
         * dropping it.
         */
        assetInstall: AssetInstallSeam? = null,
        /**
         * SPKI SHA-256 pins for the cloud host. Empty leaves the transport unpinned
         * (the signing key still authenticates commands); see [TlsPins].
         */
        tlsPins: List<String> = emptyList(),
    ): CloudConnection? {
        if (baseUrl.isEmpty() || serverPublicKeyPem.isEmpty()) return null

        // The anchor is a *set* of keys, so a rotation can overlap. A malformed anchor
        // throws rather than returning null: "no anchor configured" is a deliberate
        // bridge-only build, while "an anchor that will not parse" is a fault, and the
        // two must not look the same. See PinnedServerKeys.
        val serverKeys = PinnedServerKeys.parse(serverPublicKeyPem)

        val signer: DeviceSigner =
            KeystoreDeviceIdentity(KeyStore.getInstance(KeystoreDeviceIdentity.ANDROID_KEYSTORE))
        // The second Keystore key, for decrypting an app secret. Separate from the
        // identity key and never exposed over the bridge.
        val secretKey = SecretKey(KeyStore.getInstance(SecretKey.ANDROID_KEYSTORE))
        val uuid = DeviceUuidStore(FileUuidStorage(context)).uuid()
        // One client for both HTTP and the WebSocket, with the WebSocket heartbeat
        // enabled: OkHttp's ping fails a silently dead link so the reconnect loop
        // runs, rather than the device writing into a black hole after a NAT rebind.
        val http =
            DeviceWsClient.buildHttpClient(
                tlsPins = TlsPins.effective(context, tlsPins),
                baseUrl = baseUrl,
            )

        val enrollmentClient =
            EnrollmentClient(
                baseUrl = baseUrl,
                http = http,
                deviceIdProvider = { uuid },
            )

        // One OTA client for both paths: the APK update and a console-pushed asset
        // download are the same Range-resume, whole-percent, checksum-verified code.
        val updateClient = UpdateClient(baseUrl = baseUrl, http = http, deviceId = { uuid })

        // What this device has installed, reported to the server so the console can
        // show per-device state. Null when the app supplied no asset seam.
        val assetReporter = assetReporter(baseUrl, http, uuid, signer, assetInstall)

        val assetRunner = assetRunner(context, updateClient, assetInstall, assetReporter)

        // One queue, shared: the local data plane writes it and the reporter drains it.
        // Two instances over the same file would each hold their own copy and the
        // last writer would erase the other's events.
        val localAudit = LocalAuditQueue(File(context.filesDir, LOCAL_AUDIT_FILE))

        return CloudConnection(
            CloudConnection.Deps(
                context = context,
                signer = signer,
                uuid = uuid,
                appVersion = appBuild.version,
                enrollmentClient = enrollmentClient,
                configStore = ConfigStore(FileConfigStorage(context), ConfigVerifier(serverKeys)),
                serverKeys = serverKeys,
                wsClientFactory = { listener ->
                    DeviceWsClient(
                        baseUrl = baseUrl,
                        deviceId = uuid,
                        signer = signer,
                        http = http,
                        listener = listener,
                    )
                },
                dispatcherFactory = { deviceId ->
                    CommandDispatcher(
                        deviceId = deviceId,
                        pinnedServerKeys = serverKeys,
                        executors =
                            commandExecutors(
                                context,
                                assetInstall =
                                    assetRunner?.let { runner ->
                                        AssetInstallHandler { request -> runner.start(request) }
                                    },
                            ),
                    )
                },
                notification = DeviceNotification(context),
                // Telemetry needs the platform (battery, uptime), so the source is built
                // here; the cadence and the frame live in the connection.
                telemetrySource =
                    DeviceTelemetrySource(
                        context = context,
                        installedState = InstalledStateTarget.under(context.filesDir),
                    ),
                // The OTA flow. Staged under files/updates, which is the one path the
                // FileProvider exposes to the installer (see app's file_paths.xml).
                //
                // The callbacks drive the notification through the update: a progress
                // bar while it downloads, "downloaded, opening the installer", and —
                // after the install restarts the app — "reconnecting". The last state
                // is posted here rather than from the app's own startup, because only
                // this process knows an update was in flight.
                updateChecker =
                    UpdateChecker(
                        client = updateClient,
                        installer = apkInstaller,
                        currentVersionCode = appBuild.versionCode,
                        stagingDir = File(context.filesDir, "updates"),
                        onProgress = { check, percent ->
                            DeviceNotification(context).downloadingUpdate(check.version, percent)
                        },
                        onDownloaded = { DeviceNotification(context).updateDownloaded(it.version) },
                        onInstalling = { check ->
                            // Write the marker before the install, so the process the
                            // install starts can show "reconnecting" — this process is
                            // about to be replaced and cannot post that state itself.
                            UpdateMarker.mark(context, check.version)
                            DeviceNotification(context).applyingUpdate(check.version)
                        },
                        // A confirmed "no update available" means the offered install
                        // landed: the device now runs the newer build, so the Accept
                        // install prompt (and its button) is no longer needed. Until
                        // this fires, the prompt stays, so a cancelled install can be
                        // retried.
                        onUpToDate = { DeviceNotification(context).clearInstall() },
                    ),
                secretKeyPem = secretKey.publicKeyPem(),
                assetInstall = assetRunner,
                assetReporter = assetReporter,
                deployApplier = deployApplier(context, baseUrl, http, uuid, signer, secretKey),
                tierHint = tierHint,
                // The notification's network line is only as good as this: a validated
                // internet connection, read live, so "Connection stable" is not claimed
                // over a captive-portal Wi-Fi that reaches nothing.
                connectivityUp = { NetworkMonitor.isUp(context) },
                // Local mode is the browser talking to this device's loopback port, so
                // what happens there is buffered on disk and flushed on reconnect.
                localAudit = localAudit,
                localAuditReporter =
                    LocalAuditReporter(
                        baseUrl = baseUrl,
                        http = http,
                        deviceId = uuid,
                        signer = DeviceRequestSigner(signer, uuid),
                        queue = localAudit,
                    ),
                localRevocations =
                    LocalRevocationClient(
                        baseUrl = baseUrl,
                        http = http,
                        deviceId = uuid,
                        signer = DeviceRequestSigner(signer, uuid),
                    ),
            ),
        )
    }

    /**
     * The deploy applier: fetch, verify and install a config's apps, and write the
     * supervisor's registry.
     *
     * Everything it touches lives under `files/apps` — the host path the proot
     * launcher binds to `/home/apps` in the container — so the install renames stay on
     * one filesystem and land where the supervisor reads them.
     */
    private fun deployApplier(
        context: Context,
        baseUrl: String,
        http: OkHttpClient,
        uuid: String,
        signer: DeviceSigner,
        secretKey: SecretKey,
    ): DeployApplier {
        val appsRoot = File(context.filesDir, APPS_DIR)
        val signerForDevice = DeviceRequestSigner(signer, uuid)

        return DeployApplier(
            fetcher = ArtifactFetcher(http),
            registry = AppRegistryWriter(),
            supervisor = ControlSocketSupervisor(appControl(context)),
            stagingDir = File(appsRoot, STAGING_DIR),
            secrets =
                SecretStore(
                    key = secretKey,
                    transport =
                        HttpSecretTransport(
                            baseUrl = baseUrl,
                            http = http,
                            deviceId = uuid,
                            requestSigner = signerForDevice,
                        ),
                ),
            // App-private, NOT under files/apps: that subdirectory is bound to
            // /home/apps and readable by every app in the container.
            exposeTokens = FileExposeTokens(File(context.filesDir, "expose-tokens")),
            // The device's ABIs, so an artifact that declares an `arch` is chosen
            // for this device rather than all of them being installed over each
            // other. Most preferred first, which is the order Build reports.
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
            // What is installed, recorded on a successful apply and read by the
            // telemetry heartbeat so the server can see drift.
            installedState = InstalledStateTarget.beside(appsRoot),
        )
    }

    /**
     * A client for the the Vyzorix CLI supervisor's control socket.
     *
     * `files/apps/supervisor.sock` is the host path of the container's
     * `/home/apps/supervisor.sock`: the proot launcher binds `files/apps` to
     * `/home/apps`, so the two names are the same file. Using the host path means the
     * connector needs no knowledge of the container at all.
     */
    private fun appControl(context: Context): AppControlClient =
        AppControlClient(File(context.filesDir, "$APPS_DIR/$SUPERVISOR_SOCKET"))

    /** The APK's identity, as the connector reports and compares it. */
    data class AppBuild(
        val version: String,
        val versionCode: Int,
    )

    /**
     * The app-supplied half of a console-driven asset install.
     *
     * Grouped because the two travel together: the marker [applier] writes is the
     * marker [installed] reads, and a caller that supplies one without the other has
     * almost certainly made a wiring mistake.
     */
    data class AssetInstallSeam(
        val applier: AssetApplier,
        val installed: InstalledAssetLookup,
    )

    private fun assetReporter(
        baseUrl: String,
        http: OkHttpClient,
        uuid: String,
        signer: DeviceSigner,
        seam: AssetInstallSeam?,
    ): AssetStateReporter? {
        if (seam == null) return null

        return AssetStateReporter(
            baseUrl = baseUrl,
            http = http,
            deviceId = uuid,
            signer = DeviceRequestSigner(signer, uuid),
            snapshot = { ASSET_KINDS.mapNotNull { seam.installed.installed(it) } },
        )
    }

    private fun assetRunner(
        context: Context,
        updateClient: UpdateClient,
        seam: AssetInstallSeam?,
        reporter: AssetStateReporter?,
    ): AssetInstallRunner? {
        if (seam == null) return null

        return AssetInstallRunner(
            downloader = AssetDownloader(updateClient::downloadAsset),
            applier = seam.applier,
            installed = seam.installed,
            stagingDir = File(context.filesDir, ASSET_STAGING_DIR),
            executor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "vyzorix-asset-install").apply { isDaemon = true }
                },
            onState = { state ->
                AssetInstallNotification(context).show(
                    kind = state.request.kind,
                    name = state.request.name,
                    stage = state.stage,
                    percent = state.percent,
                    detail = state.detail,
                )
                // Report every stage except the per-tick download updates: the byte
                // reporter already covers those. Stages change only a handful of times
                // per install, so a short-lived thread per stage is cheap and keeps a
                // slow network off the install worker.
                if (state.stage != AssetInstallStage.DOWNLOADING) {
                    Thread({
                        updateClient.reportAssetStage(
                            kind = state.request.kind,
                            name = state.request.name,
                            version = state.request.version,
                            stage = state.stage.name,
                            percent = state.percent,
                            detail = state.detail,
                        )
                    }, "vyzorix-asset-progress").apply {
                        isDaemon = true
                        start()
                    }
                }
            },
            // Report on its own thread: the report is an HTTP call, and a device that
            // is offline must not hold up the install worker.
            onInstalled = { reportAsync(reporter) },
        )
    }

    /** Sends the installed snapshot off the caller's thread. Best-effort. */
    private fun reportAsync(reporter: AssetStateReporter?) {
        if (reporter == null) return

        Thread({ reporter.report() }, "vyzorix-asset-report").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * The command types this device executes.
     *
     * Kept beside [create] rather than inline so the factory stays readable: every
     * entry here is a command the server may dispatch, and a missing one is a
     * command the device reports failed rather than silently dropping.
     */
    fun commandExecutors(
        context: Context,
        assetInstall: AssetInstallHandler? = null,
    ): Map<String, CommandExecutor> =
        buildMap {
            // The bridge APIs cannot reach the container themselves; this is where the
            // connector publishes the device-shell tier they may use (bugreport's full
            // dumpstate, and anything else that needs uid 2000).
            ShellTierHolder.install(AdbShellTier(PtyContainerExec(context)))

            putAll(commandExecutorMap(context))
            // Only registered when the app supplied a handler: an unwired build must
            // report the command as unknown rather than accept and drop it.
            if (assetInstall != null) {
                put(AssetInstallCommand.NAME, AssetInstallCommand(assetInstall))
            }
        }

    private fun commandExecutorMap(context: Context): Map<String, CommandExecutor> =
        mapOf(
            "SHELL_EXEC" to
                ShellExecExecutor(
                    broker = PtyBroker(),
                    // Tier 2: once a verified adb shell exists, commands run as the
                    // device's shell user instead of the app's uid.
                    adbArgv = { command -> AdbShellProvisioner.shellArgv(context, command) },
                    containerExec = PtyContainerExec(context),
                ),
            // Container stdout/stderr and logcat for the console Logs tab. The
            // executor picks the adb shell for logcat and the container PTY for
            // docker logs, because docker lives inside the container.
            LogsFetchCommand.NAME to
                LogsFetchCommand(
                    broker = PtyBroker(),
                    adbArgv = { command -> AdbShellProvisioner.shellArgv(context, command) },
                    containerExec = PtyContainerExec(context),
                ),
            // The Vyzorix CLI app lifecycle, reached over the supervisor's socket in
            // the container's `/home/apps` bind, which is `files/apps` on this side.
            "APP_LIST" to AppCommands.List(appControl(context)),
            "APP_LOGS" to
                AppCommands.Logs(
                    appControl(context),
                    DeviceRedactor(File(context.filesDir, APPS_DIR)),
                ),
            "APP_EVENTS" to
                AppCommands.Events(
                    appControl(context),
                    DeviceRedactor(File(context.filesDir, APPS_DIR)),
                ),
            "APP_ENV" to
                AppCommands.Env(
                    appControl(context),
                    DeviceRedactor(File(context.filesDir, APPS_DIR)),
                ),
            "APP_ENV_SET" to AppCommands.SetEnv(appControl(context)),
            "APP_START" to AppCommands.Start(appControl(context)),
            "APP_STOP" to AppCommands.Stop(appControl(context)),
            "APP_RESTART" to AppCommands.Restart(appControl(context)),
            "APP_EXPOSE" to AppCommands.Expose(appControl(context)),
            "APP_UNEXPOSE" to AppCommands.Unexpose(appControl(context)),
            // Docker is provisioned from the server: the on-demand assets download,
            // install and configure the runtime, with no shell command on the device.
            "DOCKER_ENABLE" to DockerCommands.Enable(context),
            "DOCKER_DISABLE" to DockerCommands.Disable(context),
            "DOCKER_STATUS" to DockerCommands.Status(context),
            // The wireless-debugging shell tier: pair once with a code, then ready.
            "SHELL_ENABLE" to ShellCommands.Enable(context),
            "SHELL_DISABLE" to ShellCommands.Disable(context),
            "SHELL_STATUS" to ShellCommands.Status(context),
            // The console presets. They run here, not in the app, so the same
            // executor serves a frame from the WebSocket and one pushed over FCM.
            PresetCommands.STATUS to PresetCommands.status(context),
            PresetCommands.WAKE_UP to PresetCommands.wakeUp(),
            PresetCommands.WAKE_UP_UPDATER to PresetCommands.wakeUpdater(),
            // Cloud-initiated USB, gated by UsbAccessPolicy (off by default).
            "USB_ATTACH" to CommandExecutor { args -> UsbAttachCommand().execute(args) },
            "USB_DETACH" to CommandExecutor { args -> UsbDetachCommand().execute(args) },
        )

    /** Must match `ProotLauncher.APPS_DIR` — the app-storage directory. */
    private const val APPS_DIR = "apps"

    /** Scratch space for downloads and unpacking, inside the app-storage directory. */
    private const val STAGING_DIR = ".deploy-staging"

    /** Where a console-pushed asset is staged before it is verified and placed. */
    private const val ASSET_STAGING_DIR = "asset-staging"

    /** The on-disk buffer of local-mode audit events waiting for a flush. */
    private const val LOCAL_AUDIT_FILE = "local-audit.jsonl"

    /** The kinds a snapshot asks the app about, so a boot-installed asset is reported too. */
    private val ASSET_KINDS =
        listOf(
            "apk",
            "cli",
            "adb",
            "docker",
            "runsc",
            "rootfs-core",
            "rootfs-extended",
            "builder",
        )

    /** Must match the supervisor's socket name inside that directory. */
    private const val SUPERVISOR_SOCKET = "supervisor.sock"

    /** File-backed uuid storage: the identity must survive a restart. */
    private class FileUuidStorage(
        context: Context,
    ) : com.vyzorix.connector.identity.UuidStorage {
        private val file = java.io.File(context.filesDir, "device.uuid")

        override fun read(): String? = if (file.exists()) file.readText().trim() else null

        override fun write(uuid: String) {
            file.writeText(uuid)
        }
    }

    /**
     * File-backed config storage: the current document and the previous known-good
     * one, both kept verbatim (`keep_last = 2`). Two files rather than a
     * directory of versions: the recovery path that matters is "put back what worked",
     * one prior version answers it, and disk is the scarce resource on a phone.
     */
    private class FileConfigStorage(
        context: Context,
    ) : com.vyzorix.connector.config.ConfigStorage {
        private val file = java.io.File(context.filesDir, "vyzorix.v")
        private val lastGood = java.io.File(context.filesDir, "vyzorix.last-good.v")

        override fun read(): String? = if (file.exists()) file.readText() else null

        override fun write(document: String) {
            file.writeText(document)
        }

        override fun readLastGood(): String? = if (lastGood.exists()) lastGood.readText() else null

        override fun writeLastGood(document: String) {
            lastGood.writeText(document)
        }

        override fun clear() {
            file.delete()
            lastGood.delete()
        }
    }
}
