package com.vyzorix.connector.cloud

import com.vyzorix.connector.fs.FsFrame
import com.vyzorix.connector.identity.DeviceSigner
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * The device's WebSocket to the server. **The single cloud WS owner** (architecture
 * The supervisor and the PTY agent never dial the cloud; they go through this.
 *
 * Responsibilities:
 *  - connect with a signed handshake, retrying with exponential backoff;
 *  - heartbeat, so an idle connection is not reaped;
 *  - hand inbound text frames to [onTextFrame] and binary PTY frames to [onPtyFrame];
 *  - let the caller send text (command results, telemetry) and binary (PTY) frames.
 *
 * The handshake signature travels as query parameters because a WebSocket upgrade
 * cannot set the signature headers. It is base64url for the same reason — a `+`
 * decodes as a space in a query string. See `Signatures.connect`.
 *
 * Reconnect is deliberately simple and correct: one connection at a time, backoff
 * bounded, and every callback carries the generation so a late frame from a dead
 * socket is ignored rather than acted on.
 */
class DeviceWsClient(
    private val baseUrl: String,
    private val deviceId: String,
    private val signer: DeviceSigner,
    private val http: OkHttpClient,
    private val listener: Listener,
    private val backoff: Backoff = Backoff(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * The client's heartbeat.
     *
     * The server pings every 30s and reaps a peer that does not answer within 70s,
     * so a connection is not reaped while it is idle. That keeps the *server* happy;
     * it does not tell the *device* that the link has died. On a mobile network a
     * socket can be silently dropped — a NAT rebind, a radio cycle — and the device
     * would keep writing into a black hole, believing it is connected. The client
     * therefore sends its own ping and treats a missing pong as a dead link, which
     * fails the connection and lets the reconnect loop do its job.
     *
     * The interval is well under the server's reap window so a ping always beats it.
     */
    data class Heartbeat(
        val intervalSeconds: Long = DEFAULT_PING_INTERVAL_SECONDS,
    ) {
        init {
            require(intervalSeconds > 0) { "ping interval must be positive" }
        }

        companion object {
            /** Under the server's 70s reap window, so a ping always arrives first. */
            const val DEFAULT_PING_INTERVAL_SECONDS = 20L
        }
    }

    /** Callbacks for inbound traffic and lifecycle. */
    interface Listener {
        /** A text frame arrived. Its exact bytes matter; they are handed as-is. */
        fun onTextFrame(raw: String)

        /** A binary PTY frame arrived. */
        fun onPtyFrame(bytes: ByteArray)

        /**
         * A binary filesystem frame arrived.
         *
         * Binary frames are multiplexed by their first byte, which is the channel: the
         * PTY channel is 0x01 and the filesystem channel 0x02. Without the split every
         * fs frame would be handed to the terminal relay and logged as malformed.
         */
        fun onFsFrame(bytes: ByteArray)

        /** The connection is up. Used to re-fetch the config by version. */
        fun onConnected()

        /** The connection dropped; a reconnect is scheduled. */
        fun onDisconnected(
            reason: String,
            willRetry: Boolean,
        )
    }

    private val running = AtomicBoolean(false)
    private val generation = AtomicLong(0)
    private var socket: WebSocket? = null

    /** Opens the connection. Idempotent: a second call while running is a no-op. */
    fun connect() {
        if (!running.compareAndSet(false, true)) return

        openSocket(generation.get())
    }

    /** Closes the connection and stops reconnecting. */
    fun close() {
        running.set(false)
        socket?.close(NORMAL_CLOSURE, "client closing")
        socket = null
    }

    /** Sends a text frame. Returns false when there is no live socket. */
    fun sendText(text: String): Boolean = socket?.send(text) ?: false

    /** Sends a binary frame (PTY traffic). Returns false when there is no live socket. */
    fun sendBinary(bytes: ByteArray): Boolean = socket?.send(bytes.toByteString()) ?: false

    private fun openSocket(gen: Long) {
        val request = buildRequest()
        socket = http.newWebSocket(request, SocketListener(gen))
    }

    /**
     * Builds the upgrade request with the signed handshake.
     *
     * The signature covers `connect|deviceId|timestamp|nonce` and is base64url. The
     * parameters are URL-encoded so nothing in the signature is reinterpreted by
     * query parsing.
     */
    internal fun buildRequest(): Request {
        val timestamp = clock().toString()
        val nonce = DeviceRequestSigner.randomNonce()
        val canonical = Signatures.connect(deviceId, timestamp, nonce)
        val signature = signer.sign(canonical, urlSafe = true)

        // `fs_frame=binary` advertises the binary filesystem frame. It is a capability,
        // not a version: the server serves the JSON+base64 pair to a device that does not
        // ask, so an old APK and a new server keep working in both directions.
        val url =
            "$baseUrl/v1/device/$deviceId/stream" +
                "?sig_timestamp=${encode(timestamp)}" +
                "&sig_nonce=${encode(nonce)}" +
                "&sig_signature=${encode(signature)}" +
                "&fs_frame=binary"

        return Request.Builder().url(url).build()
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private inner class SocketListener(
        private val gen: Long,
    ) : WebSocketListener() {
        override fun onOpen(
            webSocket: WebSocket,
            response: Response,
        ) {
            // A successful connection resets the backoff, so a later outage starts
            // from the floor rather than the previous maximum.
            backoff.reset()
            listener.onConnected()
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) {
            if (gen != generation.get()) return
            listener.onTextFrame(text)
        }

        override fun onMessage(
            webSocket: WebSocket,
            bytes: ByteString,
        ) {
            if (gen != generation.get()) return

            val raw = bytes.toByteArray()

            // The channel byte decides who decodes the frame. Anything that is not the
            // fs channel goes to the terminal relay, which is what it always did: an
            // unknown or empty frame is rejected there and logged, not silently dropped
            // here.
            if (FsFrame.isFsFrame(raw)) {
                listener.onFsFrame(raw)
            } else {
                listener.onPtyFrame(raw)
            }
        }

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            handleDrop(gen, "closed: $code $reason")
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?,
        ) {
            handleDrop(gen, "failure: ${t.message}")
        }

        private fun handleDrop(
            gen: Long,
            reason: String,
        ) {
            // A frame from a superseded generation is ignored: only the live socket
            // schedules a reconnect, so a storm of failures cannot open several.
            if (gen != generation.get()) return

            socket = null

            if (!running.get()) {
                listener.onDisconnected(reason, willRetry = false)

                return
            }

            generation.incrementAndGet()
            val delay = backoff.next()
            listener.onDisconnected(reason, willRetry = true)
            scheduleReconnect(delay)
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        // A dedicated thread rather than a coroutine scope: the client owns no scope,
        // and the reconnect must outlive any caller. The generation guard means a
        // close() during the wait cancels the reconnect.
        val gen = generation.get()
        Thread {
            try {
                Thread.sleep(delayMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()

                return@Thread
            }

            if (running.get() && gen == generation.get()) {
                openSocket(gen)
            }
        }.apply { isDaemon = true }.start()
    }

    companion object {
        const val NORMAL_CLOSURE = 1000

        /**
         * Builds the OkHttp client the connection uses, with the heartbeat enabled.
         *
         * `pingInterval` is OkHttp's own WebSocket ping: it sends a ping every
         * interval and, if the peer does not pong within that window, fails the
         * socket. That is what turns a silently dead link into an `onFailure`, which
         * is what the reconnect loop needs — without it a mobile network dropping the
         * connection leaves the client writing into a black hole indefinitely.
         *
         * The same client is used for the device's HTTP calls, so it must not be given
         * an application-level ping there; `pingInterval` only applies to WebSocket
         * connections, which is exactly the scope the heartbeat needs.
         */
        fun buildHttpClient(
            heartbeat: Heartbeat = Heartbeat(),
            /** SPKI pins for the endpoint. Empty disables pinning; see [TlsPins]. */
            tlsPins: List<String> = emptyList(),
            /** The cloud base URL, whose host the pins apply to. */
            baseUrl: String = "",
        ): OkHttpClient =
            OkHttpClient
                .Builder()
                .pingInterval(java.time.Duration.ofSeconds(heartbeat.intervalSeconds))
                .apply {
                    TlsPins.pinner(TlsPins.hostOf(baseUrl), tlsPins)?.let { certificatePinner(it) }
                }
                .build()
    }
}

/**
 * Bounded exponential backoff with jitter.
 *
 * Bounded because an unbounded one would leave a device silent for hours after a
 * brief outage; jittered so many devices returning after a server restart do not
 * reconnect in lockstep. The server advertises `backoff 1s>30s` in the config;
 * these are the defaults until it does.
 */
class Backoff(
    private val minMs: Long = 1_000,
    private val maxMs: Long = 30_000,
    private val random: java.util.Random = java.util.Random(),
) {
    private var current = minMs

    /** The next delay and advances the sequence. */
    fun next(): Long {
        val base = current
        current = (current * 2).coerceAtMost(maxMs)

        // Full jitter: a uniform draw in [base/2, base].
        val jittered = base / 2 + (random.nextDouble() * (base / 2)).toLong()

        return jittered
    }

    /** Resets after a successful connection, so the next outage starts from the floor. */
    fun reset() {
        current = minMs
    }
}
