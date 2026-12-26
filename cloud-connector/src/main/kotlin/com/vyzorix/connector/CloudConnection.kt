package com.vyzorix.connector

import com.vyzorix.connector.cloud.TlsPins

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import com.vyzorix.bridge.ApiRouter
import com.vyzorix.connector.bridge.IdentityApi
import com.vyzorix.connector.cloud.CloudError
import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.CommandResultFrame
import com.vyzorix.connector.cloud.ConfigPoller
import com.vyzorix.connector.cloud.DeviceRequestSigner
import com.vyzorix.connector.cloud.DeviceWsClient
import com.vyzorix.connector.cloud.EnrollRequest
import com.vyzorix.connector.cloud.EnrollResponse
import com.vyzorix.connector.cloud.EnrollmentClient
import com.vyzorix.connector.cloud.NetworkMonitor
import com.vyzorix.connector.cloud.TYPE_LOCAL_REVOKE
import com.vyzorix.connector.cloud.frameTypeOf
import com.vyzorix.connector.command.AppControlClient
import com.vyzorix.connector.command.CommandDispatcher
import com.vyzorix.connector.config.ConfigError
import com.vyzorix.connector.config.ConfigStore
import com.vyzorix.connector.config.PinnedServerKeys
import com.vyzorix.connector.deploy.ApplyResult
import com.vyzorix.connector.deploy.DeployApplier
import com.vyzorix.connector.deploy.DeployReporter
import com.vyzorix.connector.enroll.EnrollOutcome
import com.vyzorix.connector.enroll.EnrollRetry
import com.vyzorix.connector.enroll.PairingCode
import com.vyzorix.connector.fs.ContainerFs
import com.vyzorix.connector.fs.FsRequestHandler
import com.vyzorix.connector.fs.SupervisorContainerFs
import com.vyzorix.connector.fs.TYPE_FS_REQUEST
import com.vyzorix.connector.identity.DeviceFactsCollector
import com.vyzorix.connector.identity.DeviceSigner
import com.vyzorix.connector.local.LocalAuditQueue
import com.vyzorix.connector.local.LocalAuditReporter
import com.vyzorix.connector.local.LocalDataServer
import com.vyzorix.connector.local.LocalRevocationClient
import com.vyzorix.connector.telemetry.TelemetryReporter
import com.vyzorix.connector.terminal.TerminalRelay
import com.vyzorix.connector.update.AssetInstallRunner
import com.vyzorix.connector.update.AssetStateReporter
import com.vyzorix.connector.update.UpdateChecker
import com.vyzorix.service.CloudLink
import com.vyzorix.service.DeviceNotification
import com.vyzorix.service.PtySessionPort
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The cloud connection, end to end: enroll, hold the WebSocket, apply the config,
 * dispatch commands.
 *
 * This is the object the foreground service owns — the "one WS owner" the
 * architecture requires. Everything below it is a pure component with its own
 * tests; this wires them and holds the lifecycle.
 *
 * The flow:
 *  1. On first run, generate the keypair (in the signer) and enroll. The server
 *     returns a pairing code; show it in a notification.
 *  2. Hold the WebSocket open. The user claims the code at the web page; the
 *     server pushes the signed config over this socket.
 *  3. Verify the config with the pinned server key, apply it, update the
 *     notification. If the device was offline at claim time, re-fetch by version.
 *  4. Commands arrive on the same socket: verify, run, report.
 */
class CloudConnection(
    private val deps: Deps,
) : CloudLink {
    /**
     * Everything the connection needs, as one object.
     *
     * Grouped rather than listed on the constructor so the parameter count stays
     * sane and the factory can build it field by field.
     */
    data class Deps(
        val context: Context,
        val signer: DeviceSigner,
        /**
         * The public half of the secret-decryption key, for enroll, or empty when the
         * build has no secret key.
         */
        val secretKeyPem: String = "",
        val uuid: String,
        val appVersion: String,
        val enrollmentClient: EnrollmentClient,
        val configStore: ConfigStore,
        /** The pinned server keys, shared with the local grant verifier. */
        val serverKeys: PinnedServerKeys,
        val wsClientFactory: (DeviceWsClient.Listener) -> DeviceWsClient,
        val dispatcherFactory: (deviceId: String) -> CommandDispatcher,
        val notification: DeviceNotification,
        // Supplies the telemetry readings. Built by the factory because it needs the
        // platform, but the cadence and the frame live here.
        val telemetrySource: TelemetryReporter.TelemetrySource,
        // The OTA flow, or null when the build has no updater (bridge-only, a test).
        // Run on connect: a device that has been offline checks as soon as it can
        // reach the server.
        val updateChecker: UpdateChecker? = null,
        // Console-driven asset installs, or null when the app supplied no applier. The
        // service reaches it only to resume/pause from the notification.
        val assetInstall: AssetInstallRunner? = null,
        // Reports the installed-asset snapshot on connect, so a device that installed
        // something while offline is visible to the console once it reconnects.
        val assetReporter: AssetStateReporter? = null,
        /**
         * Applies a verified config's apps: fetch, verify, install, write the
         * registry. Null when the build has no deploy applier (a test, bridge-only).
         */
        val deployApplier: DeployApplier? = null,
        val tierHint: Int = DeviceFactsCollector.TIER_UNROOTED,
        /** The wall clock, injected so a test can expire a pairing code without waiting. */
        val clock: () -> Long = System::currentTimeMillis,
        /**
         * Whether the device currently has a usable network.
         *
         * Read by the notification so the user sees "no network connection, but
         * still running" rather than a reassuring "running" over a dead link. Injected
         * (like the clock) so a test needs no ConnectivityManager.
         */
        val connectivityUp: () -> Boolean = { true },
        /**
         * Buffered local-mode audit events. The browser talks to the loopback port,
         * so this buffer is the only record of what happened there until a flush
         * reaches the server (R-L-11).
         */
        val localAudit: LocalAuditQueue? = null,
        /** Sends the buffer on reconnect; null when the build has no cloud. */
        val localAuditReporter: LocalAuditReporter? = null,
        /** Asks the server which leases it revoked while this device was offline. */
        val localRevocations: LocalRevocationClient? = null,
    )

    private val context = deps.context
    private val signer = deps.signer
    private val secretKeyPem = deps.secretKeyPem
    private val uuid = deps.uuid
    private val appVersion = deps.appVersion
    private val enrollmentClient = deps.enrollmentClient
    private val configStore = deps.configStore
    private val wsClientFactory = deps.wsClientFactory
    private val dispatcherFactory = deps.dispatcherFactory
    private val notification = deps.notification
    private val telemetrySource = deps.telemetrySource
    private val updateChecker = deps.updateChecker
    private val assetInstall = deps.assetInstall
    private val assetReporter = deps.assetReporter
    private val deployApplier = deps.deployApplier
    private val tierHint = deps.tierHint
    private val clock = deps.clock
    private val connectivityUp = deps.connectivityUp
    private val localAudit = deps.localAudit
    private val localAuditReporter = deps.localAuditReporter
    private val localRevocations = deps.localRevocations
    private val running = AtomicBoolean(false)

    /**
     * Leases revoked while the loopback server did not exist yet.
     *
     * A revocation can arrive before [attachPtyPort] builds the server, and dropping
     * it would leave the lease working. Held here and applied when the server starts.
     */
    private val pendingRevocations: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    /**
     * Retries a failed enroll until it succeeds.
     *
     * Enroll is the precondition for everything else: a device the server has not
     * heard of cannot open an authenticated socket, so a single failed attempt must
     * not fall through to one.
     */
    private val enrollRetry = EnrollRetry()
    private var wsClient: DeviceWsClient? = null
    private var dispatcher: CommandDispatcher? = null
    private var fsHandler: FsRequestHandler? = null
    private var containerFs: ContainerFs? = null
    private var ptyPort: PtySessionPort? = null
    private var localServer: LocalDataServer? = null
    private val localServerRebindScheduled = AtomicBoolean(false)

    /** Reports telemetry while the socket is up. Null until the connection starts. */
    private var telemetry: TelemetryReporter? = null

    /**
     * Asks for the config on the enroll cadence while the device waits to be claimed.
     *
     * Null once a config has arrived, and until [ensureEnrolled] has a cadence to
     * give it. It is the fallback for the window where the socket is not up: a
     * claimed device whose push was missed must not sit unconfigured until something
     * else happens to trigger a fetch.
     */
    private var configPoller: ConfigPoller? = null

    /**
     * Watches connectivity so the running notification can say whether the link is up.
     *
     * Null until [start]. Started alongside the socket and reaped with it.
     */
    private var networkMonitor: NetworkMonitor? = null

    /**
     * The pairing code last issued by the server, or null before enroll and once the
     * device is claimed.
     *
     * The code expires (the server's TTL), and a device that is never claimed would
     * otherwise keep displaying a dead code forever: the user typing it gets a
     * 404 and the only fix is a service restart. Holding the code lets the poller see
     * it has expired and re-enroll for a fresh one, so a live code is always on screen.
     */
    @Volatile
    private var pairingCode: PairingCode? = null

    /**
     * How often to ask for the config while waiting to be claimed, in seconds.
     *
     * Set from the enroll response; the default matches the server's when it does
     * not say. Used only until the device holds a config.
     */
    private var pollIntervalSeconds: Long = EnrollResponse.DEFAULT_POLL_INTERVAL_SECONDS

    /**
     * The device's id as the server knows it.
     *
     * It is the uuid the device generated and enrolled with — the server stores the
     * uuid as the device id — so it is known from the first run, before any network
     * call. That matters for the config re-fetch: a device that is already claimed
     * must still be able to ask for its config, and it needs this id to sign the
     * request.
     */
    private var deviceId: String = uuid

    /** The terminal relay, built once a [PtySessionPort] is attached. */
    private var terminalRelay: TerminalRelay? = null

    /**
     * Starts the connection: enroll if needed, then open the socket.
     *
     * Idempotent. Called by the service on first boot and on every start; a device
     * that is already enrolled skips straight to the socket.
     *
     * The work runs on a background thread because [start] is called from the
     * service's `onStartCommand`, which is the main thread: enroll does a blocking
     * HTTP call, and OkHttp refuses to run on the main thread
     * (`NetworkOnMainThreadException`). Doing it here rather than making every
     * caller remember keeps the one-correct-way rule.
     */
    override fun start() {
        if (!running.compareAndSet(false, true)) {
            Log.d(TAG, "cloud link already running; start ignored")

            return
        }

        // One line that says the link is live. Without it, "connection installed but
        // never enrolled" is invisible in logcat: the install log comes from the
        // Application, and nothing else marked the hand-off to the connector.
        Log.i(TAG, "cloud link starting: device=$uuid version=$appVersion tier=$tierHint")

        Thread({
            if (!running.get()) return@Thread

            // Enrollment is a precondition, not a step to attempt once. A failure here
            // means the server has never heard of this device, so opening the socket
            // would retry forever against a device that cannot be authenticated — the
            // silent, permanent stall this loop exists to remove.
            val outcome =
                enrollRetry.run(
                    shouldContinue = { running.get() },
                    attempt = { attemptEnroll() },
                    // A failed attempt must not leave "Starting…" on screen forever:
                    // say the cloud is unreachable, why, and that the device stays
                    // offline while the loop keeps retrying.
                    onRetry = { _, detail -> notification.cloudUnreachable(detail) },
                )

            if (!running.get()) return@Thread

            // A terminal refusal is not something the socket can fix: there is no
            // valid request to send, so the connection stops rather than spinning.
            // `Enrolled` and `AlreadyClaimed` both mean the server knows the device.
            if (outcome is EnrollOutcome.Rejected) {
                Log.w(TAG, "not opening the socket: enrollment was refused")
                // Terminal, so the retry loop will not clear this: show why the device
                // is staying offline rather than a permanent "Starting…".
                notification.cloudUnreachable("enrollment refused: ${outcome.detail}")

                return@Thread
            }

            if (outcome is EnrollOutcome.Stopped) return@Thread

            // A device that restarts holding a current config never reaches
            // applyConfig — the config is not stale, so nothing re-applies it — and its
            // notification therefore reverted to the service's "Not running" one even
            // though it is configured. Reconcile it from the stored config before
            // opening the socket.
            reconcileNotificationFromStoredConfig()

            openSocket()
            startNetworkMonitor()
        }, "vyzorix-cloud-start").apply { isDaemon = true }.start()
    }

    /**
     * Starts watching connectivity, so the running notification tracks the link.
     *
     * A change re-posts the notification only when a config is held — an unclaimed
     * device's notification is the pairing code, which the network state does not
     * qualify, so it is left alone. Idempotent.
     */
    private fun startNetworkMonitor() {
        if (networkMonitor != null) return

        val monitor =
            NetworkMonitor(context) { up ->
                configStore.current()?.let { config ->
                    notification.running(config.name, networkUp = up)
                }
            }
        networkMonitor = monitor
        monitor.start()
    }

    /**
     * Re-posts the "running" notification for a device that already holds a verified
     * config.
     *
     * The "running" state is otherwise posted only from [applyConfig], which runs when a
     * *new* config arrives. A device that restarts with a current config — the normal
     * case after the first claim — takes no such path, so it showed "Not running" while
     * it was in fact configured and online. A device with no stored config returns
     * early: the enroll path owns the notification for an unclaimed device.
     */
    private fun reconcileNotificationFromStoredConfig() {
        val config = configStore.current()
        if (config == null) {
            // Connected but unconfigured: say so rather than leaving "Starting…"
            // on screen, which reads as a hang.
            notification.waitingForConfig()

            return
        }

        notification.running(config.name, networkUp = connectivityUp())
    }

    /** Stops the connection. The service calls this from `onDestroy`. */
    override fun stop() {
        running.set(false)
        // Stop reporting before the socket goes: a telemetry tick after close would
        // write into a closed socket.
        telemetry?.stop()
        telemetry = null
        // The poller's fetch needs the network and a signer; neither outlives the
        // service, so it is reaped with the rest rather than left ticking.
        configPoller?.stop()
        configPoller = null
        // The connectivity callback is registered with the platform; leaving it would
        // keep waking a connection that is being torn down.
        networkMonitor?.stop()
        networkMonitor = null
        localServer?.stop()
        localServer = null
        // Unlike a socket drop — which *detaches* sessions so their shells survive a
        // reconnect — an explicit stop reaps them. The service is going away, so the
        // port and its shells go with it; leaving a detached shell behind would leak
        // it past the lifetime of the thing that owns it.
        terminalRelay?.let { relay ->
            Log.i(TAG, "stopping: reaping ${relay.openCount()} terminal session(s)")
            relay.closeAll("connection_stopped")
        }
        wsClient?.close()
        wsClient = null
    }

    /** Sends a command result over the socket. */
    fun sendResult(result: CommandResultFrame): Boolean {
        val client = wsClient ?: return false

        return client.sendText(result.toJson())
    }

    /** Sends a binary PTY frame. */
    fun sendBinary(bytes: ByteArray): Boolean = wsClient?.sendBinary(bytes) ?: false

    /** Sends a text frame (telemetry, for example). */
    fun sendText(text: String): Boolean = wsClient?.sendText(text) ?: false

    /** The device id, once known. Empty before enroll completes. */
    override fun deviceId(): String = deviceId

    /** The notification's Resume button: continue a failed or paused asset install. */
    override fun resumeAssetInstall(): Boolean = assetInstall?.resume() ?: false

    /** The notification's Pause button: stop the running install at its next checkpoint. */
    override fun pauseAssetInstall() {
        assetInstall?.pause()
    }

    /**
     * Attaches the PTY side, so user terminal frames on the cloud socket reach
     * the device's shells.
     *
     * The relay is built here because this is where the socket lives, but the shells
     * are the service's; the port is the only thing it needs from it.
     */
    override fun attachPtyPort(port: PtySessionPort) {
        ptyPort = port
        startLocalServer()
        terminalRelay =
            TerminalRelay(
                port = port,
                sendFrame = { frame -> sendBinary(frame) },
                onSessionClosed = { sessionId, reason ->
                    Log.i(TAG, "terminal $sessionId ended ($reason)")
                },
            )
    }

    /**
     * Registers the identity API, so the container can read the device's uuid and
     * public key over the bridge.
     *
     * The connector owns both values, which is why the API is registered from here
     * rather than built by the service.
     */
    override fun registerApis(router: ApiRouter) {
        val identity =
            IdentityApi(
                uuidProvider = { uuid },
                publicKeyProvider = { signer.publicKeyPem() },
            )
        router.register(IdentityApi.NAME, identity)
    }

    private companion object {
        const val TAG = "CloudConnection"
        const val LOCAL_REBIND_ATTEMPTS = 6
        const val LOCAL_REBIND_FIRST_DELAY_MS = 1_000L
        const val LOCAL_REBIND_MAX_DELAY_MS = 30_000L
    }

    @Suppress("SwallowedException")
    private fun attemptEnroll(): EnrollOutcome {
        // The server's enroll is idempotent for a pending device, so a device that
        // lost its code simply gets a fresh one. A device that is already claimed
        // returns 409, which means onboarding is done and there is nothing to show.
        val facts =
            DeviceFactsCollector.collect(
                context = context,
                deviceUuid = uuid,
                appVersion = appVersion,
                tierHint = tierHint,
            )

        val response =
            try {
                enrollmentClient.enroll(
                    EnrollRequest(
                        deviceUuid = facts.deviceUuid,
                        publicKey = signer.publicKeyPem(),
                        secretKey = secretKeyPem,
                        model = facts.model,
                        manufacturer = facts.manufacturer,
                        osVersion = facts.osVersion,
                        apiLevel = facts.apiLevel,
                        appVersion = facts.appVersion,
                        deviceClass = facts.deviceClass,
                        buildId = facts.buildId,
                        securityPatch = facts.securityPatch,
                        supportedAbis = facts.supportedAbis,
                        ramBytes = facts.ramBytes,
                        storageBytes = facts.storageBytes,
                        tierHint = facts.tierHint,
                    ),
                )
            } catch (e: CloudError) {
                if (e.isAlreadyClaimed) {
                    // Onboarding is done: no code to show, go straight to the socket.
                    Log.i(TAG, "device is already claimed; skipping the pairing code")

                    return EnrollOutcome.AlreadyClaimed
                }

                // A rate limit or a server fault is transient and worth retrying; a
                // validation error is the server refusing the request itself, and
                // repeating it only repeats the refusal.
                Log.i(TAG, "enroll did not complete (retryable=${e.isRetryable}): ${e.message}")

                return if (e.isRetryable) {
                    EnrollOutcome.Transient(e.message ?: "retryable error")
                } else {
                    EnrollOutcome.Rejected(e.message ?: "refused")
                }
            } catch (
                @Suppress("SwallowedException") e: IOException,
            ) {
                // Any transport failure — DNS, TLS, a blocked cleartext request — is
                // transient: a phone that is offline at boot is the normal case, not
                // an error. The retry loop waits and tries again, and an uncaught
                // exception here would take the whole service down.
                Log.w(TAG, "enroll failed at the transport: ${e.message}")

                return EnrollOutcome.Transient(e.message ?: "transport failure")
            }

        deviceId = response.deviceId
        pollIntervalSeconds = response.pollIntervalSeconds

        val code =
            PairingCode.from(
                code = response.pairingCode,
                display = response.pairingDisplay,
                expiresAt = response.expiresAt,
                expiresInSeconds = response.expiresInSeconds,
            )
        // Held so the poller can refresh it once it expires: the device enrolls once,
        // and without this a code that lapses while the device waits to be claimed is
        // shown forever even though the server has already forgotten it.
        pairingCode = code
        notification.waiting(code.display)

        // The code is shown; now wait to be claimed. The socket push is the primary
        // path, but a device whose socket is not up yet would otherwise sit
        // unconfigured after a claim, so the server's cadence is honoured here.
        startConfigPolling()

        return EnrollOutcome.Enrolled
    }

    /**
     * Starts asking for the config on the cadence the enroll response gave.
     *
     * A no-op once a config is held: the poller is only for the unclaimed window,
     * and the socket push and the reconnect-time version check keep it current after
     * that. Idempotent.
     */
    private fun startConfigPolling() {
        if (configStore.current() != null) return
        if (configPoller != null) return

        val poller =
            ConfigPoller(
                intervalSeconds = pollIntervalSeconds,
                fetch = { fetchConfigOnce() },
            )
        configPoller = poller
        poller.start()
    }

    /**
     * Fetches the config once, applies it when it is new, and reports whether the
     * device now holds one. Used by the poller as its cadence tick.
     */
    private fun fetchConfigOnce(): Boolean {
        // While the device waits to be claimed its pairing code can lapse. Re-enroll
        // for a fresh one first, so the code on screen is always claimable — a lapsed
        // code is otherwise only fixable by restarting the service.
        refreshPairingCodeIfExpired()

        val requestSigner = wsRequestSigner() ?: return false

        return try {
            val response = enrollmentClient.fetchConfig(requestSigner)
            if (configStore.isStale(response.version)) {
                applyConfig(response.version, response.document)
            }

            // applyConfig stores it on success, so a config is held exactly when the
            // store reports one. A refused document leaves the store empty and the
            // poller keeps trying, which is what we want.
            configStore.current() != null
        } catch (e: CloudError) {
            // Offline, or not claimed yet. The next tick retries.
            Log.d(TAG, "config poll failed: ${e.message}")

            false
        }
    }

    /**
     * Re-enrolls for a fresh pairing code when the one on screen has expired.
     *
     * The server issues the code once, at enroll, with a TTL and no way for the device
     * to extend it. A device that sits unclaimed past that TTL would otherwise show a
     * code the server has already forgotten — the user types it and gets a 404,
     * and only a service restart fixes it. Re-enrolling is idempotent for an unclaimed
     * device (the server refreshes the pending record) and mints a new code, so this
     * keeps a claimable code on screen for as long as the device waits.
     */
    private fun refreshPairingCodeIfExpired() {
        val code = pairingCode ?: return
        if (!code.needsRefresh(clock())) return

        Log.i(TAG, "pairing code near or past expiry; re-enrolling for a fresh one")

        when (attemptEnroll()) {
            EnrollOutcome.Enrolled -> Log.i(TAG, "a fresh pairing code is on screen")
            // Claimed while the code was expiring: there is no code to show any more.
            EnrollOutcome.AlreadyClaimed -> pairingCode = null
            // Transient (offline) or terminal: leave the state as it is and let the next
            // tick retry. A terminal refusal has already stopped the connection.
            else -> Unit
        }
    }

    private fun openSocket() {
        val listener =
            object : DeviceWsClient.Listener {
                override fun onTextFrame(raw: String) {
                    handleTextFrame(raw)
                }

                override fun onFsFrame(bytes: ByteArray) {
                    // A binary fs request is served by the same handler as the text one,
                    // and answered in the same encoding it arrived in.
                    if (!ensureFsHandler().handleBinary(bytes)) {
                        Log.w(TAG, "dropped an fs frame that could not be served")
                    }
                }

                override fun onPtyFrame(bytes: ByteArray) {
                    val relay = terminalRelay
                    if (relay == null) {
                        Log.w(TAG, "a binary PTY frame arrived with no port attached; dropped")

                        return
                    }

                    if (!relay.onFrame(bytes)) {
                        Log.w(TAG, "dropped a malformed PTY frame")
                    }
                }

                override fun onConnected() {
                    // The server re-OPENs every session it still holds. Give it a
                    // moment, then close detached sessions it did not re-open: they
                    // are orphans from a server restart and would otherwise hold the
                    // device's session cap until the ten-minute TTL.
                    terminalRelay?.let { relay ->
                        if (relay.beginReconcile() > 0) {
                            Thread({
                                runCatching { Thread.sleep(TerminalRelay.RECONCILE_GRACE_MS) }
                                val orphaned = relay.finishReconcile()
                                if (orphaned > 0) {
                                    Log.i(
                                        TAG,
                                        "reaped $orphaned orphaned terminal session(s) " +
                                            "after reconnect",
                                    )
                                }
                            }, "vyzorix-pty-reconcile").apply { isDaemon = true }.start()
                        }

                        // Reap any detached session that outlived its TTL while we
                        // were offline.
                        val reaped = relay.reapDetached()
                        if (reaped > 0) {
                            Log.i(TAG, "reaped $reaped detached terminal session(s) on connect")
                        }
                    }

                    // The socket is the trigger to reconcile the config: a device that
                    // was offline at claim time has none, and one whose config changed
                    // holds a stale version.
                    fetchConfigOnce()

                    // Report telemetry on this connection. Started here rather than at
                    // start() so a report is never attempted before there is a socket,
                    // and reported once immediately so a device that just came online is
                    // not invisible for a whole interval.
                    startTelemetry()

                    // Check for a newer build. On its own thread: the check is a quick
                    // request, but a download is tens of megabytes and must not stall
                    // the socket's reader. A device that is offline simply does not
                    // check; the next connect does.
                    updateChecker?.let { checker ->
                        Thread({ checker.runOnce() }, "vyzorix-update-check").apply {
                            isDaemon = true
                            start()
                        }
                    }

                    // Report the installed-asset snapshot on this connection. A device
                    // that installed while offline is otherwise invisible to the
                    // console until it pushes again.
                    assetReporter?.let { reporter ->
                        Thread({ reporter.report() }, "vyzorix-asset-report").apply {
                            isDaemon = true
                            start()
                        }
                    }

                    // Local mode: flush what the loopback data plane buffered while
                    // offline, and drop any lease revoked in the meantime. Both are
                    // on their own thread because each is a network round-trip.
                    Thread({ syncLocalMode() }, "vyzorix-local-sync").apply {
                        isDaemon = true
                        start()
                    }
                }

                override fun onDisconnected(
                    reason: String,
                    willRetry: Boolean,
                ) {
                    // A terminal outlives the socket now. Rather than reaping every
                    // session, detach them: the shells keep running, their output is
                    // buffered up to a bound, and a reconnect re-opens the same session
                    // ids, which the relay re-binds to the surviving shells (see
                    // TerminalRelay.detachAll). A shell is only lost if the reconnect
                    // does not come before the detached TTL, or the service stops.
                    terminalRelay?.let { relay ->
                        Log.i(
                            TAG,
                            "socket dropped: detaching ${relay.openCount()} terminal session(s)",
                        )
                        relay.detachAll()
                    }
                }
            }

        wsClient = wsClientFactory(listener)
        dispatcher = dispatcherFactory(deviceId)
        wsClient?.connect()
    }

    private fun ensureFsHandler(): FsRequestHandler =
        fsHandler
            ?: FsRequestHandler(
                fs = containerFs(),
                send = { text -> sendText(text) },
                sendBinary = { frame -> sendBinary(frame) },
            ).also {
                fsHandler =
                    it
            }

    private fun containerFs(): ContainerFs =
        containerFs
            ?: SupervisorContainerFs(
                AppControlClient(File(context.filesDir, "apps/supervisor.sock")),
            ).also { containerFs = it }

    /**
     * Starts the loopback data plane. It serves the terminal and file APIs to a
     * browser on this phone; the signed grant, not the socket, is the authority.
     */
    private fun startLocalServer() {
        val existing = localServer
        if (existing != null) {
            // The object exists whether or not it is listening. A bind that failed
            // once - the previous process still holding 8765 after a framework
            // restart - must be retried rather than latched, or local mode stays dead
            // for the life of the process while the device still looks online.
            if (!existing.isRunning) retryLocalServerBind(existing)

            return
        }

        localServer =
            LocalDataServer(
                deviceId = uuid,
                serverKeys = deps.serverKeys,
                fs = containerFs(),
                ptyPort = ptyPort,
                version = appVersion,
                log = { message -> Log.i(TAG, message) },
                audit = { event -> localAudit?.record(event) },
                online = connectivityUp,
                // The identity key signs the channel handshake, so the console can
                // prove the loopback peer is this device.
                deviceSigner = signer,
                screenManager =
                    com.vyzorix.screens.ScreenManagerHolder
                        .forContext(context),
                iconLoader = { packageName, size -> loadIcon(packageName, size) },
                context = context,
            ).also { server ->
                server.start()
                // A revocation that arrived before the server existed is applied now,
                // not lost.
                for (grantId in pendingRevocations) server.revoke(grantId)
                pendingRevocations.clear()
                if (!server.isRunning) retryLocalServerBind(server)
            }
    }

    /**
     * Re-attempts the loopback bind with backoff.
     *
     * The local data plane starts with the service, which is exactly when the
     * previous process may still be releasing the port. Bounded, daemon, and silent
     * once it succeeds.
     */
    private fun retryLocalServerBind(server: LocalDataServer) {
        if (!localServerRebindScheduled.compareAndSet(false, true)) return

        Thread(
            {
                try {
                    var delay = LOCAL_REBIND_FIRST_DELAY_MS
                    var attempt = 0
                    while (attempt < LOCAL_REBIND_ATTEMPTS && !server.isRunning) {
                        Thread.sleep(delay)
                        if (server.isRunning) break

                        server.start()
                        if (server.isRunning) {
                            Log.i(TAG, "local data plane bound on retry after ${delay}ms")

                            break
                        }
                        delay = (delay * 2).coerceAtMost(LOCAL_REBIND_MAX_DELAY_MS)
                        attempt += 1
                    }
                    if (!server.isRunning) {
                        Log.w(TAG, "local data plane still not bound; local mode is unavailable")
                    }
                } finally {
                    localServerRebindScheduled.set(false)
                }
            },
            "vyzorix-local-rebind",
        ).apply { isDaemon = true }.start()
    }

    /** Renders a package icon to PNG for the launcher's `icons_request`. */
    private fun loadIcon(
        packageName: String,
        size: Int,
    ): ByteArray? {
        val drawable =
            runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
                ?: return null
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()

        return out.toByteArray()
    }

    /** Ends a lease locally: closes its sessions and refuses it from now on. */
    private fun revokeLocalGrant(grantId: String) {
        if (grantId.isEmpty()) return

        val server = localServer
        if (server == null) {
            pendingRevocations.add(grantId)

            return
        }

        Log.i(TAG, "local grant $grantId revoked by the server")
        server.revoke(grantId)
    }

    /** Flushes buffered local-mode audit events and applies revocations missed offline. */
    private fun syncLocalMode() {
        localAuditReporter?.let { reporter ->
            val flushed = reporter.flush()
            if (flushed > 0) Log.i(TAG, "flushed $flushed buffered local audit event(s)")
        }

        localRevocations?.let { client ->
            for (grantId in client.fetch()) revokeLocalGrant(grantId)
        }
    }

    private fun handleTextFrame(raw: String) {
        val type = frameTypeOf(raw)

        if (type == TYPE_LOCAL_REVOKE) {
            val grantId =
                runCatching {
                    CloudJson.json
                        .parseToJsonElement(
                            raw,
                        ).jsonObject["grantId"]
                        ?.jsonPrimitive
                        ?.content
                }.getOrNull().orEmpty()
            revokeLocalGrant(grantId)

            return
        }

        if (type == TYPE_FS_REQUEST) {
            ensureFsHandler().handle(raw)

            return
        }

        val dispatcher =
            this.dispatcher ?: run {
                Log.w(TAG, "a frame arrived before the dispatcher existed; dropped")

                return
            }

        val handled = dispatcher.handle(raw)

        when (handled) {
            is CommandDispatcher.Handled.Result -> {
                // Report the outcome; if the socket is gone the send is lost, and the
                // device's HTTP fallback (POST .../command/:id/result) is what a real
                // deployment uses to close that gap.
                val sent = sendResult(handled.result)
                Log.i(
                    TAG,
                    "command ${handled.result.dispatchId} finished " +
                        "(success=${handled.result.success}), result sent=$sent",
                )
            }
            is CommandDispatcher.Handled.Config -> applyConfig(handled.version, handled.document)
            is CommandDispatcher.Handled.Dropped -> {
                // A refused frame is dropped. The reason is logged here rather than in
                // the dispatcher, which has no logger: a silently dropped frame is
                // impossible to diagnose from a device, and a config frame that failed
                // verification must leave a trace.
                Log.w(TAG, "dropped a frame: ${handled.reason}")
            }
            is CommandDispatcher.Handled.Ignored -> {
                // A frame that is not a command and not a config: the server's
                // telemetry `broadcast` echo is the one seen in the field. It is
                // normal, not a failure, so it is logged at debug rather than as a
                // dropped frame — a per-tick warning here read as a persistent fault.
                Log.d(TAG, "ignored a frame: ${handled.reason}")
            }
        }
    }

    // A config that does not verify is refused and the previous one kept: the device
    // stays configured with what it had, and because the version stays stale the next
    // reconnect re-fetches.
    @Suppress("SwallowedException")
    private fun applyConfig(
        version: Int,
        document: String,
    ) {
        try {
            val config = configStore.apply(document)
            // The signed document is the one place a pin can be learned safely; it
            // applies on the next connection, which is where the client is rebuilt.
            if (TlsPins.setRuntime(context, config.tlsPins)) {
                Log.i(TAG, "transport pins updated from config (${config.tlsPins.size})")
            }
            notification.running(config.name, networkUp = connectivityUp())
            // Tell the server the base config landed. Only app deploys reported this
            // before, so a device with no apps looked unconfigured from the server
            // even after it was running.
            sendText(DeployReporter.frame(ApplyResult.ok(version)).toJson())
            // A config means the device is claimed, so the pairing code is spent: drop
            // it so the poller stops trying to refresh it.
            pairingCode = null
            // A config has arrived, so the waiting is over: the socket push and the
            // reconnect-time version check own it from here.
            configPoller?.stop()
            configPoller = null
            // The config carries the reporting cadence, so applying it retunes the
            // telemetry reporter: the server can slow reporting across devices without a
            // new APK.
            telemetry?.updateInterval(config.heartbeatSeconds)
            Log.i(
                TAG,
                "applied config version $version (telemetry every ${config.heartbeatSeconds}s)",
            )

            applyApps(config)
        } catch (e: ConfigError) {
            Log.w(TAG, "refused a config: ${e.message}")
            notification.configRefused(e.message.orEmpty())
            // Report the refusal too: the server logs the reason, and the console can
            // show a device that is up but not configured with why.
            sendText(
                DeployReporter
                    .frame(ApplyResult.refused(version, "config_refused", e.message.orEmpty()))
                    .toJson(),
            )
        }
    }

    /**
     * Applies the config's apps, and reports the outcome over the socket.
     *
     * A refusal is reported, not thrown: the config is verified and stored, so the
     * device stays configured with what it had, and the user gets the reason
     * This runs off the frame-handling path — the fetch is a blocking
     * download — so it does not stall the socket.
     */
    private fun applyApps(config: com.vyzorix.connector.config.DeviceConfig) {
        val applier = deployApplier ?: return
        if (config.apps.isEmpty()) return

        Thread({
            val result =
                try {
                    applier.apply(config)
                } catch (
                    @Suppress("SwallowedException") e: Exception,
                ) {
                    // An unexpected failure (a rename that would not complete, a
                    // registry that could not be written) must still be reported: a
                    // silent apply thread is a deploy the user never hears about.
                    Log.w(TAG, "deploy failed: ${e.message}")

                    ApplyResult.refused(config.version, "apply_failed", e.message.orEmpty())
                }

            if (!result.success) {
                Log.w(TAG, "deploy refused: ${result.reason} (${result.detail})")
                // The applier changed nothing, so restore the config the device is
                // actually running. The version then differs from the server's, so the
                // next reconnect re-fetches and retries.
                configStore.rollback()
            }
            sendText(DeployReporter.frame(result).toJson())
        }, "vyzorix-deploy-apply").apply { isDaemon = true }.start()
    }

    /**
     * Starts telemetry reporting on the current socket, reporting once immediately.
     *
     * Idempotent per connection: an `onConnected` after a reconnect restarts the
     * reporter against the new socket. The interval starts from the config if one is
     * held, so a reconnecting device reports at the user's cadence from the
     * first tick.
     */
    private fun startTelemetry() {
        telemetry?.stop()

        val reporter =
            TelemetryReporter(
                source = telemetrySource,
                send = { frame -> wsClient?.sendText(frame) ?: false },
                deviceId = deviceId,
                appVersion = appVersion,
                initialIntervalSeconds =
                    configStore.current()?.heartbeatSeconds
                        ?: TelemetryReporter.DEFAULT_INTERVAL_SECONDS,
            )
        telemetry = reporter
        reporter.start()
    }

    /** The per-request signer for the config re-fetch. Null before a device id exists. */
    private fun wsRequestSigner(): DeviceRequestSigner? {
        if (deviceId.isEmpty()) return null

        return DeviceRequestSigner(
            signer = signer,
            deviceId = deviceId,
        )
    }
}
