package com.vyzorix.container.adb

import android.util.Log
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket

/**
 * The wireless-debugging pairing, run in this process — the part that removes the address and the
 * port from the user's side.
 *
 * <p>A person reads one thing off the phone, the six-digit code. Everything else is derived: the
 * pairing port from the device's own mDNS, 64 bytes exported from the TLS channel so the exchange
 * is bound to this connection, then SPAKE2 over `code || keyingMaterial`. Our adb public key
 * travels as the peer info, encrypted with the SPAKE2 key, and adbd registers it.
 *
 * <p>The certificate is deliberately not verified: adbd presents a self-signed one and the
 * authentication is SPAKE2's job.
 */
class AdbPairingClient(
    private val host: String,
    private val port: Int,
    private val code: String,
    private val key: AdbPairingKey,
) : Closeable {
    private var socket: Socket? = null
    private var ssl: SSLSocket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var spake: PairingSpake2.Session? = null

    /** Runs the whole exchange. True when adbd accepted our key. */
    fun start(): Boolean {
        try {
            if (!open()) {
                return false
            }
            if (!exchangeSpake2()) {
                return false
            }

            return exchangePeerInfo()
        } catch (t: Throwable) {
            Log.w(TAG, "pairing failed", t)

            return false
        } finally {
            close()
        }
    }

    private fun open(): Boolean {
        val raw = Socket(host, port)
        raw.tcpNoDelay = true
        socket = raw

        val sslSocket = key.sslContext.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        ssl = sslSocket
        sslSocket.startHandshake()
        input = DataInputStream(sslSocket.inputStream)
        output = DataOutputStream(sslSocket.outputStream)

        val material = exportKeyingMaterial(sslSocket) ?: return false
        val codeBytes = code.toByteArray(StandardCharsets.UTF_8)
        val password = ByteArray(codeBytes.size + material.size)
        codeBytes.copyInto(password)
        material.copyInto(password, codeBytes.size)
        spake = PairingSpake2.client(password)

        return spake != null
    }

    private fun exchangeSpake2(): Boolean {
        val session = spake ?: return false
        writePacket(TYPE_SPAKE2, session.message())
        val theirs = readPacket(TYPE_SPAKE2) ?: return false

        return session.process(theirs)
    }

    private fun exchangePeerInfo(): Boolean {
        val session = spake ?: return false
        val peerInfo = ByteBuffer.allocate(PEER_INFO_SIZE).order(ByteOrder.BIG_ENDIAN)
        peerInfo.put(PEER_TYPE_RSA_PUBLIC_KEY)
        peerInfo.put(pad(key.adbPublicKey, PEER_INFO_SIZE - 1))

        val sealed = session.cipher(peerInfo.array()) ?: return false
        writePacket(TYPE_PEER_INFO, sealed)

        val theirSealed = readPacket(TYPE_PEER_INFO) ?: return false
        val theirPlain = session.cipher(theirSealed) ?: return false
        if (theirPlain.size != PEER_INFO_SIZE) {
            Log.w(TAG, "peer info was ${theirPlain.size} bytes, expected $PEER_INFO_SIZE")

            return false
        }

        // SPAKE2 derives a key whatever the password was; the confirmation is this message. A wrong
        // code yields a decryption that is the right length and pure noise, so the type byte is what
        // tells the two apart — without this a wrong code looked like a successful pairing.
        if (theirPlain[0] != PEER_TYPE_RSA_PUBLIC_KEY) {
            Log.w(TAG, "peer info did not decrypt to a public key: wrong pairing code?")

            return false
        }

        return true
    }

    private fun writePacket(type: Byte, payload: ByteArray) {
        val out = output ?: error("no stream")
        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        header.put(HEADER_VERSION)
        header.put(type)
        header.putInt(payload.size)
        out.write(header.array())
        out.write(payload)
        out.flush()
    }

    private fun readPacket(expected: Byte): ByteArray? {
        val stream = input ?: return null
        val header = ByteArray(HEADER_SIZE)
        stream.readFully(header)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get()
        val type = buffer.get()
        val length = buffer.int
        if (version != HEADER_VERSION || type != expected || length < 0 || length > MAX_PAYLOAD) {
            Log.w(TAG, "unexpected packet: v=$version type=$type length=$length")

            return null
        }
        val payload = ByteArray(length)
        stream.readFully(payload)

        return payload
    }

    override fun close() {
        spake?.close()
        spake = null
        runCatching { ssl?.close() }
        runCatching { socket?.close() }
        ssl = null
        socket = null
        input = null
        output = null
    }

    companion object {
        private const val TAG = "AdbPairing"

        private const val HEADER_VERSION: Byte = 1
        private const val HEADER_SIZE = 6
        private const val TYPE_SPAKE2: Byte = 0
        private const val TYPE_PEER_INFO: Byte = 1
        private const val PEER_TYPE_RSA_PUBLIC_KEY: Byte = 0
        private const val PEER_INFO_SIZE = 8192
        private const val MAX_PAYLOAD = PEER_INFO_SIZE * 2

        private const val EXPORTED_LABEL = "adb-label\u0000"
        private const val EXPORTED_SIZE = 64

        /**
         * `Conscrypt.exportKeyingMaterial` is the only way to read TLS keying material on Android
         * and it lives in a platform class, so it is called by reflection: no hidden-API stub, and
         * a platform without it fails the pairing rather than the build.
         */
        private fun exportKeyingMaterial(socket: SSLSocket): ByteArray? =
            runCatching {
                val conscrypt = Class.forName("com.android.org.conscrypt.Conscrypt")
                val method =
                    conscrypt.getMethod(
                        "exportKeyingMaterial",
                        SSLSocket::class.java,
                        String::class.java,
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType,
                    )

                method.invoke(null, socket, EXPORTED_LABEL, null, EXPORTED_SIZE) as? ByteArray
            }
                .onFailure { Log.w(TAG, "keying material unavailable", it) }
                .getOrNull()

        private fun pad(bytes: ByteArray, size: Int): ByteArray {
            if (bytes.size >= size) {
                return bytes.copyOf(size)
            }
            val out = ByteArray(size)
            bytes.copyInto(out)

            return out
        }
    }
}
