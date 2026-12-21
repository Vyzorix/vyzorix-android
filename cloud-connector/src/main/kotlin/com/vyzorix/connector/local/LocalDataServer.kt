// The literals below are wire data (regex tables and JSON payloads). Splitting
// them would make them harder to check against the format they encode.
@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.local

import android.content.Context
import com.vyzorix.bridge.ApiCatalogue
import com.vyzorix.bridge.ApiRouter
import com.vyzorix.bridge.SessionTokenRegistry
import com.vyzorix.bridge.apis.AppLaunchDisplayApi
import com.vyzorix.bridge.apis.ScreenCreateApi
import com.vyzorix.bridge.apis.ScreenDestroyApi
import com.vyzorix.bridge.apis.ScreenInputApi
import com.vyzorix.bridge.apis.ScreenListApi
import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.PtyFrame
import com.vyzorix.connector.command.SupervisorReply
import com.vyzorix.connector.config.PinnedServerKeys
import com.vyzorix.connector.fs.ContainerFs
import com.vyzorix.connector.identity.DeviceSigner
import com.vyzorix.connector.terminal.TerminalRelay
import com.vyzorix.screens.ScreenManager
import com.vyzorix.service.PtySessionPort
import com.vyzorix.service.SessionIdentity
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The device-local data plane: the terminal and file APIs on a loopback port.
 *
 * The cloud console runs in the browser, not on the device, so local mode is the
 * browser connecting to this port instead of routing bytes through the relay. The
 * authorization is still the server's: every request carries a signed
 * [LocalGrant], and this server verifies it against the pinned key and enforces
 * the expiry itself.
 *
 * The socket binds `127.0.0.1` only. The server speaks the same PTY frame protocol
 * and the same filesystem shapes as the cloud paths, so the browser has one engine.
 */
class LocalDataServer(
    private val deviceId: String,
    private val serverKeys: PinnedServerKeys,
    private val fs: ContainerFs,
    private val ptyPort: PtySessionPort?,
    private val version: String = "",
    private val log: (String) -> Unit = {},
    /**
     * Where a local session or file event is recorded. The server is not in the
     * data path, so this buffer is the only way an offline session or write
     * reaches the audit trail (R-L-11).
     */
    private val audit: ((LocalAuditEvent) -> Unit)? = null,
    /** Whether the device has a network right now, for the audit `mode`. */
    private val online: () -> Boolean = { true },
    /** The loopback port; 0 lets the OS choose, which is what a test wants. */
    private val port: Int = PORT,
    /**
     * The device's hardware-backed identity key. It signs the channel handshake, so
     * the console can prove it is talking to this device and not to whatever else
     * may have bound the port first. Null disables local mode entirely: an
     * unauthenticated data plane is not offered.
     */
    private val deviceSigner: DeviceSigner? = null,
    /**
     * The virtual-screen manager. Null disables the screen data plane; the terminal
     * and file APIs still work.
     */
    private val screenManager: ScreenManager? = null,
    /** Loads a package icon as PNG bytes for the launcher's `icons_request`. */
    private val iconLoader: ((packageName: String, size: Int) -> ByteArray?)? = null,
    /** The app context, so the local API endpoint can dispatch the bridge handlers. */
    private val context: Context? = null,
) {
    private val running = AtomicBoolean(false)

    /**
     * The listening socket, replaced on every bind attempt.
     *
     * A socket that failed to bind is not a reliable thing to bind again, and this
     * port is contested: after a framework restart the service comes back while the
     * previous process may still be releasing it. A fresh socket per attempt is what
     * makes the retry in [start] safe.
     */
    @Volatile
    private var serverSocket: ServerSocket = ServerSocket()

    /**
     * Why the last bind failed, or null once bound.
     *
     * The console cannot read this, but the log can, and "the port is not answering"
     * without a reason is the state that made this hard to diagnose.
     */
    @Volatile
    var lastBindFailure: String? = null
        private set

    /** Whether the port is bound right now. A failed bind leaves this false. */
    val isRunning: Boolean get() = running.get()

    /** Fingerprint of [deviceSigner]'s public key; empty when there is no signer. */
    private val deviceKeyFingerprint: String =
        deviceSigner
            ?.let { signer ->
                runCatching { LocalChannel.fingerprint(signer.publicKeyPem()) }
                    .onFailure { log("could not fingerprint the device key: ${it.message}") }
                    .getOrDefault("")
            }.orEmpty()

    /** Live handshakes, by channel id. Bounded and reaped: a page that goes away must not leak keys. */
    private val channels = ConcurrentHashMap<String, ActiveChannel>()

    /**
     * One handshake's keys and its two channels.
     *
     * The channels are created once and reused: each holds a replay window, and a
     * fresh instance per request would forget every message id it had already
     * accepted — which is exactly the state that makes a replay impossible.
     */
    private class ActiveChannel(
        keys: ChannelKeys,
        @Volatile var lastUsed: Long,
    ) {
        val http: SecureChannel = keys.deviceChannel(LocalChannel.TRANSPORT_HTTP)
        val ws: SecureChannel = keys.deviceChannel(LocalChannel.TRANSPORT_WS)
    }

    /** The port actually bound, which differs from [port] when 0 was asked for. */
    val boundPort: Int
        get() = serverSocket.localPort

    @Volatile
    private var lastActivity = System.currentTimeMillis()

    /**
     * Revoked lease ids, oldest first (R-L-5).
     *
     * Bounded: a lease lives at most 24 h, so a revocation older than the last few
     * hundred cannot match anything still in use. An unbounded set would be a slow
     * leak on a device that runs for months.
     */
    private val revokedGrants: MutableSet<String> =
        java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** Live local browser connections, by socket. */
    private val peers: MutableMap<Socket, Peer> = ConcurrentHashMap()

    /** Which connection owns each session, so output and revocation reach the right one. */
    private val sessionOwners: MutableMap<String, Peer> = ConcurrentHashMap()

    private class Peer(
        val grant: LocalGrant,
        val socket: Socket,
        val output: OutputStream,
        val channel: SecureChannel,
    ) {
        @Volatile
        var screenRelay: ScreenRelay? = null
    }

    /**
     * One relay for every local connection, keyed by session id.
     *
     * A session outlives the browser socket exactly as it does on the cloud path:
     * the relay keeps the shell and buffers its output, and a reconnect with the
     * same session id reattaches. One relay is what makes that possible; a relay
     * per connection would lose the shell the moment the socket dropped.
     */
    private val relay: TerminalRelay? by lazy {
        val port = ptyPort ?: return@lazy null

        TerminalRelay(
            port = port,
            sendFrame = { frame -> routeOutput(frame) },
            onSessionClosed = { sessionId, reason -> onSessionEnded(sessionId, reason) },
        )
    }

    fun start() {
        if (running.get()) return

        // Bind before claiming to be running: a socket that failed to bind must not
        // make start() look successful, or the caller has no way to tell that a retry
        // is needed.
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(HOST), port))
        } catch (t: Throwable) {
            runCatching { socket.close() }
            running.set(false)
            lastBindFailure = t.message ?: t.javaClass.simpleName
            log("local data plane could not bind $HOST:$port: $lastBindFailure")

            return
        }

        serverSocket = socket
        if (!running.compareAndSet(false, true)) {
            runCatching { socket.close() }

            return
        }
        lastBindFailure = null

        log("local data plane listening on $HOST:${socket.localPort}")
        thread(isDaemon = true, name = "vyzorix-local-accept") {
            while (running.get()) {
                val client =
                    try {
                        socket.accept()
                    } catch (t: Throwable) {
                        break
                    }
                thread(isDaemon = true, name = "vyzorix-local-conn") { serve(client) }
            }
        }

        // A shell whose browser never came back is reclaimed by its own TTL rather
        // than waiting for the service to stop.
        thread(isDaemon = true, name = "vyzorix-local-reaper") {
            while (running.get()) {
                runCatching { Thread.sleep(REAP_INTERVAL_MS) }
                if (!running.get()) break
                val reaped = relay?.reapDetached() ?: 0
                if (reaped > 0) log("reaped $reaped detached local session(s)")

                // Idle handshakes expire on the clock, not only when the next one
                // arrives: a page that went away must not leave keys behind.
                val now = System.currentTimeMillis()
                channels.entries.removeIf { now - it.value.lastUsed > CHANNEL_TTL_MS }
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket.close() }
        for (peer in peers.values) {
            runCatching { peer.socket.close() }
        }
        relay?.closeAll("service_stopped")
    }

    /**
     * Drops one lease and every session it opened (R-L-5).
     *
     * Called when the server pushes a `local_revoke` while the device is online,
     * and when the device fetches revocations it missed while offline. Closing the
     * socket ends the connection's read loop; closing the sessions stops the
     * shells, which is the part that matters — a revoked lease must not keep a
     * shell running.
     */
    fun revoke(grantId: String) {
        if (grantId.isEmpty()) return

        synchronized(revokedGrants) {
            revokedGrants.add(grantId)
            while (revokedGrants.size > MAX_REVOKED_GRANTS) {
                val oldest = revokedGrants.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }

        val doomed = peers.values.filter { it.grant.grantId == grantId }
        for (peer in doomed) {
            peers.remove(peer.socket)
            runCatching { peer.socket.close() }
        }

        val sessionIds = sessionOwners.filterValues { it.grant.grantId == grantId }.keys.toList()
        for (sessionId in sessionIds) {
            sessionOwners.remove(sessionId)
            relay?.closeSession(sessionId, "grant_revoked")
        }

        if (doomed.isNotEmpty() || sessionIds.isNotEmpty()) {
            log("revoked local grant $grantId: closed ${sessionIds.size} session(s)")
        }
    }

    /** True when a lease has been revoked and must be refused. */
    fun isRevoked(grantId: String): Boolean =
        grantId.isNotEmpty() && revokedGrants.contains(grantId)

    /**
     * Remembers a completed handshake, reaping the oldest when the table is full.
     *
     * A browser page holds one channel; several tabs hold several. The bound is
     * what keeps a page that navigates away from leaving keys behind forever.
     */
    private fun rememberChannel(
        channelId: String,
        keys: ChannelKeys,
    ) {
        val now = System.currentTimeMillis()
        channels.entries.removeIf { now - it.value.lastUsed > CHANNEL_TTL_MS }
        while (channels.size >= MAX_CHANNELS) {
            val oldest = channels.entries.minByOrNull { it.value.lastUsed } ?: break
            channels.remove(oldest.key)
        }
        channels[channelId] = ActiveChannel(keys, now)
    }

    /** Resolves a channel id to one transport's channel, refreshing its idle timer. */
    private fun touchChannel(
        channelId: String,
        transport: String,
    ): SecureChannel? {
        if (channelId.isEmpty()) return null

        val active = channels[channelId] ?: return null
        if (System.currentTimeMillis() - active.lastUsed > CHANNEL_TTL_MS) {
            channels.remove(channelId)

            return null
        }
        active.lastUsed = System.currentTimeMillis()

        return if (transport == LocalChannel.TRANSPORT_HTTP) active.http else active.ws
    }

    private fun routeOutput(frame: ByteArray): Boolean {
        val sessionId =
            runCatching { PtyFrame.decode(frame).sessionId }.getOrNull() ?: return false
        val peer = sessionOwners[sessionId] ?: return false

        return sendFrame(peer.output, OP_BINARY, peer.channel.seal(frame))
    }

    private fun onSessionEnded(
        sessionId: String,
        reason: String,
    ) {
        val owner = sessionOwners.remove(sessionId)
        log("local terminal $sessionId ended ($reason)")

        if (owner != null) {
            record(
                LocalAuditEvent(
                    kind = LocalAuditEvent.KIND_SESSION,
                    userId = owner.grant.userId,
                    sessionId = sessionId,
                    grantId = owner.grant.grantId,
                    op = "close",
                    reason = reason,
                ),
            )
        }
    }

    private fun record(event: LocalAuditEvent) {
        val sink = audit ?: return

        runCatching { sink(event.copy(mode = if (online()) "local" else "local-offline")) }
            .onFailure { log("could not buffer a local audit event: ${it.message}") }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val raw = readHeaderBlock(input) ?: return
            val request = parseRequest(raw, input) ?: return

            if (request.headers["upgrade"]?.equals("websocket", true) == true) {
                serveWebSocket(client, input, output, request)

                return
            }

            serveHttp(request, output)
        } catch (t: Throwable) {
            log("local request failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun serveHttp(
        request: Request,
        output: OutputStream,
    ) {
        val origin = request.headers["origin"]

        if (request.method == "OPTIONS") {
            respond(output, 204, ByteArray(0), "text/plain", origin)

            return
        }

        val uri = runCatching { URI(request.target) }.getOrNull()
        if (uri == null) {
            respondJson(output, 400, errorJson("malformed request"), origin)

            return
        }

        when (uri.path) {
            HEALTH_PATH -> {
                val body =
                    """{"ok":true,"deviceId":${quote(
                        deviceId,
                    )},"version":${quote(version)},"encrypted":true}"""
                respond(output, 200, body.toByteArray(), "application/json", origin)
            }
            HANDSHAKE_PATH -> serveHandshake(request, output, origin)
            RPC_PATH -> serveRpc(request, output, origin)
            // The data plane is reachable only through the encrypted channel. A
            // plaintext request is refused rather than served: serving it would be a
            // silent downgrade of everything this mode promises.
            else ->
                respondJson(
                    output,
                    400,
                    errorJson("local data requests must use the encrypted channel"),
                    origin,
                )
        }
    }

    /**
     * Answers a channel handshake.
     *
     * No lease is required and none is sent: the answer is a signature over the
     * caller's ephemeral key, useful only to the caller that generated that key. The
     * lease travels inside the first sealed request, so it never crosses the wire in
     * the clear.
     */
    private fun serveHandshake(
        request: Request,
        output: OutputStream,
        origin: String?,
    ) {
        val signer = deviceSigner
        if (signer == null || deviceKeyFingerprint.isEmpty()) {
            respondJson(output, 503, errorJson("the encrypted channel is not available"), origin)

            return
        }

        val body = jsonBody(request.body)
        if (body == null || body.int("v", 0) != LocalChannel.VERSION) {
            respondJson(output, 400, errorJson("unsupported channel handshake"), origin)

            return
        }

        val clientPublicKey = body.str("clientPub")
        val nonce = body.str("nonce")
        if (clientPublicKey.isEmpty() || nonce.isEmpty()) {
            respondJson(output, 400, errorJson("the handshake needs a key and a nonce"), origin)

            return
        }

        val peer =
            try {
                LocalChannel.decodePublicKey(clientPublicKey)
            } catch (t: Throwable) {
                respondJson(output, 400, errorJson("the handshake key is not a P-256 key"), origin)

                return
            }

        val ephemeral = LocalChannel.generateEphemeral()
        val devicePublicKey = LocalChannel.encodePublicKey(ephemeral.public)
        val transcript = LocalChannel.transcript(deviceId, clientPublicKey, devicePublicKey, nonce)

        val shared =
            try {
                LocalChannel.agree(ephemeral.private, peer)
            } catch (t: Throwable) {
                respondJson(output, 400, errorJson("the handshake key could not be used"), origin)

                return
            }

        val signature =
            try {
                LocalChannel.signTranscript(signer, transcript)
            } catch (t: Throwable) {
                log("local handshake could not be signed: ${t.message}")
                respondJson(output, 503, errorJson("the device key is unavailable"), origin)

                return
            }

        val channelId =
            LocalChannel.encode(
                ByteArray(CHANNEL_ID_BYTES).also { RANDOM.nextBytes(it) },
            )
        rememberChannel(channelId, LocalChannel.deriveKeys(shared, transcript))

        val response =
            "{" +
                "\"v\":${LocalChannel.VERSION}," +
                "\"channelId\":${quote(channelId)}," +
                "\"devicePub\":${quote(devicePublicKey)}," +
                "\"deviceKey\":${quote(signer.publicKeyPem())}," +
                "\"signature\":${quote(signature)}," +
                "\"keyFingerprint\":${quote(deviceKeyFingerprint)}" +
                "}"

        respond(output, 200, response.toByteArray(), "application/json", origin)
    }

    /**
     * Serves one sealed request.
     *
     * The envelope carries the lease, so authorization still happens here — it just
     * happens after decryption, which is what keeps the lease off the wire.
     */
    private fun serveRpc(
        request: Request,
        output: OutputStream,
        origin: String?,
    ) {
        val channel =
            touchChannel(
                request.headers["x-vyzorix-channel"].orEmpty(),
                LocalChannel.TRANSPORT_HTTP,
            )
        if (channel == null) {
            respondJson(output, 409, errorJson("the encrypted channel is not established"), origin)

            return
        }

        val opened = channel.open(request.body)
        if (opened == null) {
            respondJson(output, 400, errorJson("the encrypted request could not be opened"), origin)

            return
        }

        val envelope =
            runCatching {
                CloudJson.json.parseToJsonElement(String(opened, Charsets.UTF_8)).jsonObject
            }.getOrNull()
        if (envelope == null) {
            respondJson(output, 400, errorJson("the encrypted request is not understood"), origin)

            return
        }

        // From here on every answer is sealed, including a refusal: once the channel
        // exists there is no reason to say anything in the clear, and a sealed
        // refusal keeps the console's error path uniform.
        val reply = serveSealedRequest(envelope)
        val sealed =
            channel.seal(
                (
                    "{\"status\":${reply.status}," +
                        "\"contentType\":${quote(reply.contentType)}," +
                        "\"body\":${quote(Base64.getEncoder().encodeToString(reply.body))}}"
                ).toByteArray(Charsets.UTF_8),
            )

        respond(output, 200, sealed, "application/octet-stream", origin)
    }

    /** Verifies the lease carried in the envelope and runs the operation. */
    private fun serveSealedRequest(envelope: JsonObject): Reply {
        val grant =
            LocalGrants.verify(
                envelope.str("grant"),
                deviceId,
                serverKeys,
                deviceKeyFingerprint,
            )
        if (grant == null || revokedGrants.contains(grant.grantId)) {
            return jsonReply(401, errorJson("a valid local grant is required"))
        }

        val uri = runCatching { URI(envelope.str("path")) }.getOrNull()
        if (uri == null || !uri.path.startsWith("/")) {
            return jsonReply(400, errorJson("malformed request"))
        }

        val body =
            envelope.str("body").let { encoded ->
                if (encoded.isEmpty()) {
                    ByteArray(0)
                } else {
                    runCatching { Base64.getDecoder().decode(encoded) }.getOrDefault(ByteArray(0))
                }
            }

        return dispatch(envelope.str("method").ifEmpty { "GET" }, uri, body, grant)
    }

    /** The bridge handlers the launcher and screens need, built once. */
    private val apiRouter: ApiRouter? by lazy {
        if (context == null) return@lazy null
        val manager = screenManager ?: return@lazy null

        ApiCatalogue
            .registerAll(ApiRouter())
            .register(AppLaunchDisplayApi.NAME, AppLaunchDisplayApi(manager))
            .register(ScreenListApi.NAME, ScreenListApi(manager))
            .register(ScreenCreateApi.NAME, ScreenCreateApi(manager))
            .register(ScreenDestroyApi.NAME, ScreenDestroyApi(manager))
            .register(ScreenInputApi.NAME, ScreenInputApi(manager))
    }

    /**
     * One bridge API call from the console, over the sealed local channel.
     *
     * The lease's `apiAllowlist` is the authorization: a screens lease may call the
     * screen APIs and nothing else. The handler's own permission check still runs
     * inside the router, so this is not a second, weaker gate.
     */
    private fun dispatchApi(
        body: ByteArray,
        grant: LocalGrant,
    ): Reply {
        val payload = jsonBody(body) ?: return jsonReply(400, errorJson("malformed request"))
        val api = payload.str("api")
        if (api.isEmpty()) return jsonReply(400, errorJson("api is required"))
        if (api !in
            grant.apiAllowlist
        ) {
            return jsonReply(403, errorJson("this lease may not call $api"))
        }

        val ctx = context ?: return jsonReply(503, errorJson("the bridge is not available"))
        val router = apiRouter ?: return jsonReply(503, errorJson("the bridge is not available"))
        val args =
            (payload["args"] as? JsonObject)?.entries?.associate { (key, value) ->
                key to ((value as? JsonPrimitive)?.content ?: "")
            } ?: emptyMap()

        val token =
            SessionTokenRegistry().issue(
                "local",
                deviceId,
                grant.userId,
                grant.apiAllowlist.toSet(),
            )
        val outcome = router.dispatch(ctx, token, api, args)
        val json =
            outcome.json
                ?: """{"error":{"kind":${quote(outcome.error?.kind ?: "internal")},"detail":${quote(
                    outcome.error?.detail ?: "",
                )}}}"""

        return Reply(
            if (outcome.isOk) 200 else 400,
            json.toByteArray(Charsets.UTF_8),
            "application/json",
        )
    }

    /** One response from the filesystem surface, before it is sealed or written. */
    private data class Reply(
        val status: Int,
        val body: ByteArray,
        val contentType: String = "application/json",
    )

    /**
     * Runs one filesystem operation. The shapes are the remote ones exactly, so the
     * console keeps one engine; only the transport differs.
     */
    private fun dispatch(
        method: String,
        uri: URI,
        body: ByteArray,
        grant: LocalGrant,
    ): Reply {
        val apiPath = "/v1/dashboard/device/$deviceId/api"
        if (method == "POST" && uri.path == apiPath) return dispatchApi(body, grant)

        val prefix = "/v1/dashboard/device/$deviceId/fs"
        if (!uri.path.startsWith(prefix)) return jsonReply(404, errorJson("not found"))

        val suffix = uri.path.removePrefix(prefix)
        val query = query(uri.rawQuery)

        return when {
            method == "GET" && suffix.isEmpty() -> {
                val path = query["path"] ?: "/"
                if (!grant.allows(READ)) return forbid(grant, "list", path)
                reply(grant, "list", path, fs.list(path))
            }
            method == "GET" && suffix == "/stat" -> {
                val path = query["path"] ?: ""
                if (!grant.allows(READ)) return forbid(grant, "stat", path)
                reply(grant, "stat", path, fs.stat(path))
            }
            method == "GET" && suffix == "/read" -> {
                val path = query["path"] ?: ""
                if (!grant.allows(READ)) return forbid(grant, "read", path)
                reply(
                    grant,
                    "read",
                    path,
                    fs.read(path, query.long("offset"), query.int("length"), confirm = false),
                )
            }
            method == "GET" && suffix == "/read-secret" -> {
                val path = query["path"] ?: ""
                if (!grant.allows(WRITE)) return forbid(grant, "read-secret", path)
                reply(
                    grant,
                    "read-secret",
                    path,
                    fs.read(path, query.long("offset"), query.int("length"), confirm = true),
                )
            }
            method == "PUT" && suffix == "/write" -> {
                val path = query["path"] ?: ""
                if (!grant.allows(WRITE)) return forbid(grant, "write", path)
                reply(
                    grant,
                    "write",
                    path,
                    fs.write(
                        path,
                        Base64.getEncoder().encodeToString(body),
                        query.long("offset"),
                        query["truncate"] == "true",
                        query["append"] == "true",
                        query["confirm"] == "true",
                        query.long("expectedMtime", -1),
                        query.long("expectedSize", -1),
                    ),
                )
            }
            method == "POST" && suffix == "/mkdir" -> {
                val payload = jsonBody(body)
                val path = payload?.str("path").orEmpty()
                if (!grant.allows(WRITE)) return forbid(grant, "mkdir", path)
                reply(
                    grant,
                    "mkdir",
                    path,
                    fs.mkdir(path, payload?.bool("recursive") ?: true),
                )
            }
            method == "POST" && suffix == "/rename" -> {
                val payload = jsonBody(body)
                val path = payload?.str("from").orEmpty()
                if (!grant.allows(WRITE)) return forbid(grant, "rename", path)
                reply(
                    grant,
                    "rename",
                    path,
                    fs.rename(
                        path,
                        payload?.str("to").orEmpty(),
                        payload?.long("expectedMtime", -1) ?: -1,
                        payload?.long("expectedSize", -1) ?: -1,
                        payload?.bool("confirm") ?: false,
                    ),
                )
            }
            method == "POST" && suffix == "/copy" -> {
                val payload = jsonBody(body)
                val path = payload?.str("from").orEmpty()
                if (!grant.allows(WRITE)) return forbid(grant, "copy", path)
                reply(
                    grant,
                    "copy",
                    path,
                    fs.copy(
                        path,
                        payload?.str("to").orEmpty(),
                        payload?.bool("overwrite") ?: false,
                        payload?.bool("confirm") ?: false,
                    ),
                )
            }
            method == "DELETE" && suffix.isEmpty() -> {
                val path = query["path"] ?: ""
                if (!grant.allows(DELETE)) return forbid(grant, "remove", path)
                reply(grant, "remove", path, fs.remove(path, query["recursive"] == "true"))
            }
            else -> jsonReply(404, errorJson("not found"))
        }
    }

    private fun jsonReply(
        status: Int,
        body: String,
    ): Reply = Reply(status, body.toByteArray(Charsets.UTF_8))

    /** Answers a refused operation and records the refusal: a denied write is an event. */
    private fun forbid(
        grant: LocalGrant,
        op: String,
        path: String,
    ): Reply {
        recordFile(grant, op, path, LocalAuditEvent.RESULT_DENIED, "capability")

        return jsonReply(403, errorJson("this grant does not permit that action"))
    }

    /** Answers a filesystem reply and records the operation with its outcome. */
    private fun reply(
        grant: LocalGrant,
        op: String,
        path: String,
        result: SupervisorReply,
    ): Reply {
        recordFile(
            grant,
            op,
            path,
            if (result.ok) LocalAuditEvent.RESULT_SUCCESS else LocalAuditEvent.RESULT_FAILURE,
            result.error.orEmpty(),
        )

        return if (result.ok) {
            Reply(200, (result.result ?: "{}").toByteArray(Charsets.UTF_8))
        } else {
            jsonReply(400, errorJson(result.error ?: "filesystem request failed"))
        }
    }

    private fun recordFile(
        grant: LocalGrant,
        op: String,
        path: String,
        result: String,
        reason: String,
    ) {
        record(
            LocalAuditEvent(
                kind = LocalAuditEvent.KIND_FILE,
                userId = grant.userId,
                grantId = grant.grantId,
                op = op,
                path = path,
                result = result,
                reason = reason,
            ),
        )
    }

    /**
     * Serves the encrypted terminal socket.
     *
     * The channel is established over HTTP first, so the socket only carries sealed
     * frames. The first one must be a sealed `hello` naming the lease; until it
     * verifies, nothing is opened and no output is routed.
     */
    private fun serveWebSocket(
        client: Socket,
        input: InputStream,
        output: OutputStream,
        request: Request,
    ) {
        val uri = runCatching { URI(request.target) }.getOrNull()
        val channel =
            touchChannel(
                uri?.let { query(it.rawQuery)["channel"] }.orEmpty(),
                LocalChannel.TRANSPORT_WS,
            )
        if (channel == null) {
            respondJson(
                output,
                401,
                errorJson("the encrypted channel is not established"),
                request.headers["origin"],
            )

            return
        }

        val key = request.headers["sec-websocket-key"] ?: return
        val accept =
            Base64.getEncoder().encodeToString(
                MessageDigest
                    .getInstance("SHA-1")
                    .digest((key + WS_GUID).toByteArray(Charsets.ISO_8859_1)),
            )
        val handshake =
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(handshake.toByteArray(Charsets.ISO_8859_1))
        output.flush()

        val relay = this.relay
        if (relay == null && screenManager == null) {
            sendSealed(
                output,
                channel,
                """{"type":"pty_error","sessionId":"","error":"terminal is not available"}""",
            )

            return
        }

        var peer: Peer? = null

        try {
            while (running.get()) {
                val frame = readFrame(input) ?: break

                when (frame.opcode) {
                    OP_BINARY -> {
                        // Fail closed: an envelope that does not open ends the socket.
                        // Treating it as plaintext would be the downgrade this whole
                        // channel exists to prevent.
                        val opened = channel.open(frame.payload) ?: break

                        val current = peer
                        if (current == null) {
                            peer = admit(opened, client, output, channel) ?: break
                        } else {
                            handleSealed(relay, current, channel, opened, output)
                        }
                    }
                    OP_PING -> sendFrame(output, OP_PONG, frame.payload)
                    OP_CLOSE -> return
                    else -> break
                }

                val active = peer ?: continue
                if (revokedGrants.contains(active.grant.grantId)) break

                val now = System.currentTimeMillis()
                if (now >= active.grant.expiresAt || now - lastActivity > IDLE_WINDOW_MS) break
                lastActivity = now
            }
        } finally {
            val active = peer
            if (active != null) {
                peers.remove(client)
                active.screenRelay?.close()
                // Only this connection's shells are detached: another browser on the
                // phone may be holding its own. A reconnect with the same session id
                // reattaches and flushes what the shell printed meanwhile.
                for (sessionId in sessionOwners.filterValues { it === active }.keys) {
                    sessionOwners.remove(sessionId)
                    relay?.detachSession(sessionId)
                }
            }
        }
    }

    /**
     * Handles the sealed `hello` that opens a socket: verifies the lease and binds
     * the connection to it. Returns null (and the caller closes the socket) when the
     * message is not a hello or the lease does not verify.
     */
    private fun admit(
        opened: ByteArray,
        client: Socket,
        output: OutputStream,
        channel: SecureChannel,
    ): Peer? {
        val hello =
            runCatching {
                CloudJson.json.parseToJsonElement(String(opened, Charsets.UTF_8)).jsonObject
            }.getOrNull() ?: return null
        if (hello.str("type") != "hello") return null

        val grant =
            LocalGrants.verify(
                hello.str("grant"),
                deviceId,
                serverKeys,
                deviceKeyFingerprint,
            )
        if (grant == null || revokedGrants.contains(grant.grantId)) {
            sendSealed(
                output,
                channel,
                """{"type":"pty_error","sessionId":"","error":"a valid local grant is required"}""",
            )

            return null
        }

        val peer = Peer(grant, client, output, channel)
        peers[client] = peer
        sendSealed(output, channel, """{"type":"hello_ok","deviceId":${quote(deviceId)}}""")

        return peer
    }

    /**
     * Routes one decrypted socket message.
     *
     * A PTY frame starts with its channel byte (`0x01`); a control message is JSON.
     * That first byte is the discriminator, so the same sealed socket carries both
     * without a wrapper frame.
     */
    private fun handleSealed(
        relay: TerminalRelay?,
        peer: Peer,
        channel: SecureChannel,
        opened: ByteArray,
        output: OutputStream,
    ) {
        if (opened.isEmpty()) return

        if (opened[0] == ScreenFrames.CHANNEL) {
            val screens = peer.screenRelay
            if (screens == null) {
                sendSealed(
                    output,
                    channel,
                    """{"type":"screens_error","screenId":"","code":"screens_unavailable","detail":"no screen is open on this socket"}""",
                )
            } else {
                screens.handleBinary(opened)
            }

            return
        }

        if (opened[0] == CHANNEL_PTY) {
            if (relay == null) {
                sendSealed(
                    output,
                    channel,
                    """{"type":"pty_error","sessionId":"","error":"terminal is not available"}""",
                )

                return
            }
            relay.onFrame(opened)

            return
        }

        handleControl(relay, peer.grant, peer, String(opened, Charsets.UTF_8), output, channel)
    }

    private fun sendSealed(
        output: OutputStream,
        channel: SecureChannel,
        text: String,
    ): Boolean = sendFrame(output, OP_BINARY, channel.seal(text.toByteArray(Charsets.UTF_8)))

    private fun handleControl(
        relay: TerminalRelay?,
        grant: LocalGrant,
        peer: Peer,
        text: String,
        output: OutputStream,
        channel: SecureChannel,
    ) {
        val obj =
            runCatching { CloudJson.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val type = obj.str("type")

        if (type.startsWith("screens_") || type == "icons_request") {
            val screens =
                peer.screenRelay
                    ?: screenRelayFor(peer, grant, output, channel)
                    ?: run {
                        sendSealed(
                            output,
                            channel,
                            """{"type":"screens_error","screenId":"","code":"screens_unavailable","detail":"screens are not available"}""",
                        )

                        return
                    }
            screens.handleControl(text)

            return
        }

        if (relay == null) {
            sendSealed(
                output,
                channel,
                """{"type":"pty_error","sessionId":"","error":"terminal is not available"}""",
            )

            return
        }

        val sessionId = obj.str("sessionId")
        if (sessionId.isEmpty()) return

        when (type) {
            "pty_open" -> {
                // The per-device cap is enforced here as it is on the server: a
                // local lease must not be a way around it (R-L-6).
                if (!relay.isOpen(sessionId) && relay.openCount() >= MAX_SESSIONS) {
                    sendSealed(
                        output,
                        channel,
                        """{"type":"pty_error","sessionId":${quote(
                            sessionId,
                        )},"error":"session limit reached"}""",
                    )

                    return
                }

                val identity =
                    SessionIdentity(
                        user = grant.userId,
                        name = grant.userName,
                        email = grant.email,
                        org = grant.orgId,
                        orgName = grant.orgName,
                        role = grant.role,
                        roleLabel = grant.roleLabel,
                        tier = grant.tier,
                        expiresAt = grant.expiresAt,
                        allowlist = grant.apiAllowlist,
                    )
                val payload =
                    PtyFrame.resizePayload(obj.int("rows", 24), obj.int("cols", 80)) +
                        identity.toJson().toByteArray(Charsets.UTF_8)
                val opened = relay.onFrame(PtyFrame.encode(PtyFrame.TYPE_OPEN, payload, sessionId))
                if (opened) {
                    sessionOwners[sessionId] = peer
                    record(
                        LocalAuditEvent(
                            kind = LocalAuditEvent.KIND_SESSION,
                            userId = grant.userId,
                            sessionId = sessionId,
                            grantId = grant.grantId,
                            op = "open",
                        ),
                    )
                    sendSealed(
                        output,
                        channel,
                        """{"type":"pty_opened","sessionId":${quote(sessionId)}}""",
                    )
                } else {
                    sendSealed(
                        output,
                        channel,
                        """{"type":"pty_error","sessionId":${quote(
                            sessionId,
                        )},"error":"the shell could not be opened"}""",
                    )
                }
            }
            "pty_resize" ->
                relay.onFrame(
                    PtyFrame.encodeResize(sessionId, obj.int("rows", 24), obj.int("cols", 80)),
                )
            "pty_close" ->
                relay.onFrame(PtyFrame.encode(PtyFrame.TYPE_CLOSE, ByteArray(0), sessionId))
            else -> Unit
        }
    }

    /** The per-peer screen relay, created on first use. */
    private fun screenRelayFor(
        peer: Peer,
        grant: LocalGrant,
        output: OutputStream,
        channel: SecureChannel,
    ): ScreenRelay? {
        peer.screenRelay?.let { return it }
        val manager = screenManager ?: return null

        return ScreenRelay(
            manager = manager,
            allowlist = grant.apiAllowlist.toSet(),
            sendText = { text -> sendSealed(output, channel, text) },
            sendBinary = { bytes -> sendFrame(output, OP_BINARY, channel.seal(bytes)) },
            iconLoader = iconLoader,
        ).also { peer.screenRelay = it }
    }

    private fun respondJson(
        output: OutputStream,
        status: Int,
        body: String,
        origin: String?,
    ) {
        respond(output, status, body.toByteArray(Charsets.UTF_8), "application/json", origin)
    }

    private fun respond(
        output: OutputStream,
        status: Int,
        body: ByteArray,
        contentType: String,
        origin: String?,
    ) {
        val head =
            buildString {
                append("HTTP/1.1 $status ${reason(status)}\r\n")
                append("Content-Type: $contentType\r\n")
                append("Content-Length: ${body.size}\r\n")
                append("Connection: close\r\n")
                append("Access-Control-Allow-Origin: ${origin ?: "*"}\r\n")
                append("Vary: Origin\r\n")
                append("Access-Control-Allow-Methods: GET, PUT, POST, DELETE, OPTIONS\r\n")
                append(
                    "Access-Control-Allow-Headers: Authorization, Content-Type, X-Vyzorix-Channel\r\n",
                )
                append("Access-Control-Allow-Private-Network: true\r\n")
                append("Access-Control-Max-Age: 600\r\n")
                append("\r\n")
            }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun sendFrame(
        output: OutputStream,
        opcode: Int,
        payload: ByteArray,
    ): Boolean {
        val header =
            when {
                payload.size < 126 ->
                    byteArrayOf((0x80 or opcode).toByte(), payload.size.toByte())
                payload.size <= 0xFFFF ->
                    byteArrayOf(
                        (0x80 or opcode).toByte(),
                        126.toByte(),
                        (payload.size shr 8).toByte(),
                        payload.size.toByte(),
                    )
                else ->
                    ByteArray(10).also { headerBytes ->
                        headerBytes[0] = (0x80 or opcode).toByte()
                        headerBytes[1] = 127
                        for (index in 0..7) {
                            headerBytes[2 + index] =
                                ((payload.size.toLong() shr (8 * (7 - index))) and 0xFF).toByte()
                        }
                    }
            }

        return try {
            synchronized(output) {
                output.write(header)
                output.write(payload)
                output.flush()
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun readFrame(input: InputStream): WsFrame? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) return null

        val opcode = first and 0x0F
        val masked = second and 0x80 != 0
        var length = (second and 0x7F).toLong()

        if (length == 126L) {
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) return null
            length = ((hi shl 8) or lo).toLong()
        } else if (length == 127L) {
            length = 0
            repeat(8) {
                val next = input.read()
                if (next < 0) return null
                length = (length shl 8) or next.toLong()
            }
        }

        if (length < 0 || length > MAX_FRAME) return null

        val mask = if (masked) ByteArray(4).also { readFully(input, it) } else null
        val payload = ByteArray(length.toInt())
        readFully(input, payload)
        if (mask != null) {
            for (index in payload.indices) {
                payload[index] = (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
            }
        }

        return WsFrame(opcode, payload)
    }

    private fun readFully(
        input: InputStream,
        buffer: ByteArray,
    ) {
        var read = 0
        while (read < buffer.size) {
            val count = input.read(buffer, read, buffer.size - read)
            if (count < 0) throw IllegalStateException("connection closed mid-frame")
            read += count
        }
    }

    private fun readHeaderBlock(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var state = 0

        while (out.size() < MAX_HEADER_BYTES) {
            val byte = input.read()
            if (byte < 0) return null
            out.write(byte)
            state =
                when {
                    byte == '\r'.code && (state == 0 || state == 2) -> state + 1
                    byte == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
            if (state == 4) return out.toString(Charsets.ISO_8859_1.name())
        }

        return null
    }

    private fun parseRequest(
        raw: String,
        input: InputStream,
    ): Request? {
        val lines = raw.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val requestLine = lines[0].split(" ")
        if (requestLine.size < 2) return null

        val headers =
            lines
                .drop(1)
                .mapNotNull { line ->
                    val index = line.indexOf(':')
                    if (index <= 0) {
                        null
                    } else {
                        line.substring(0, index).trim().lowercase() to
                            line.substring(index + 1).trim()
                    }
                }.toMap()

        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body =
            if (length > 0) {
                if (length > MAX_BODY) return null
                val bytes = ByteArray(length)
                readFully(input, bytes)
                bytes
            } else {
                ByteArray(0)
            }

        return Request(requestLine[0].uppercase(), requestLine[1], headers, body)
    }

    private fun jsonBody(body: ByteArray): JsonObject? =
        runCatching {
            CloudJson.json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
        }.getOrNull()

    private fun query(raw: String?): Map<String, String> =
        raw
            ?.split("&")
            ?.mapNotNull { part ->
                if (part.isEmpty()) return@mapNotNull null
                val index = part.indexOf('=')
                if (index < 0) {
                    decode(part) to ""
                } else {
                    decode(part.substring(0, index)) to decode(part.substring(index + 1))
                }
            }?.toMap()
            ?: emptyMap()

    private fun decode(value: String): String =
        runCatching { java.net.URLDecoder.decode(value, Charsets.UTF_8.name()) }
            .getOrDefault(value)

    private fun errorJson(message: String): String =
        """{"error":{"code":"VALIDATION_FAILED","message":${quote(message)}}}"""

    private fun quote(value: String): String =
        CloudJson.json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value))

    private fun reason(status: Int): String =
        when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }

    private fun LocalGrant.allows(action: String): Boolean = allowlist.contains(action)

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.content ?: ""

    private fun JsonObject.int(
        key: String,
        fallback: Int,
    ): Int = (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: fallback

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false

    private fun JsonObject.long(
        key: String,
        fallback: Long,
    ): Long = (this[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: fallback

    private fun Map<String, String>.int(key: String): Int = this[key]?.toIntOrNull() ?: 0

    private fun Map<String, String>.long(
        key: String,
        fallback: Long = 0,
    ): Long = this[key]?.toLongOrNull() ?: fallback

    private data class Request(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private data class WsFrame(
        val opcode: Int,
        val payload: ByteArray,
    )

    companion object {
        const val PORT = 8765
        const val HOST = "127.0.0.1"

        /** The only plaintext endpoint: liveness, with nothing but the device id in it. */
        const val HEALTH_PATH = "/__local/health"

        /** Establishes the encrypted channel. Carries no secret. */
        const val HANDSHAKE_PATH = "/__local/handshake"

        /** The only data endpoint, and it carries ciphertext only. */
        const val RPC_PATH = "/__local/rpc"

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_HEADER_BYTES = 64 * 1024

        // A sealed RPC carries a base64 file chunk inside JSON, so the envelope is
        // larger than the chunk itself (256 KiB -> ~350 KiB). The bound is the
        // transport's, and the payload is authenticated before it is parsed.
        private const val MAX_BODY = 1024 * 1024 + 1
        private const val MAX_FRAME = 64 * 1024
        private const val IDLE_WINDOW_MS = 15 * 60 * 1000L

        /** How long an idle handshake is kept before its keys are forgotten. */
        private const val CHANNEL_TTL_MS = 15 * 60 * 1000L

        /** How many concurrent browser channels one device serves. */
        private const val MAX_CHANNELS = 8

        /** How many revoked lease ids are remembered; a lease lives at most 24 h. */
        private const val MAX_REVOKED_GRANTS = 512

        private const val CHANNEL_ID_BYTES = 16

        private val RANDOM = java.security.SecureRandom()

        /** The PTY frame channel byte: the first byte of every terminal frame. */
        private const val CHANNEL_PTY: Byte = 0x01

        /** Matches the server's per-device cap, so a lease cannot exceed it (R-L-6). */
        private const val MAX_SESSIONS = 4

        /** How often a shell left by a browser that never came back is reaped. */
        private const val REAP_INTERVAL_MS = 60 * 1000L

        private const val OP_BINARY = 0x2
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA

        private const val READ = "devices.shell.read"
        private const val WRITE = "devices.shell.write"
        private const val DELETE = "devices.shell.delete"
    }
}
