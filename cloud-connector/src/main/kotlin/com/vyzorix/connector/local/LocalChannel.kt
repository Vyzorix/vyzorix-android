package com.vyzorix.connector.local

import com.vyzorix.connector.identity.DeviceSigner
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The end-to-end channel between the console and this device's loopback data plane.
 *
 * ## Why application-layer crypto
 *
 * Local mode is the browser talking to `127.0.0.1`, and the browser will not accept
 * a self-signed certificate for that origin, so TLS is not available to us. Plain
 * loopback HTTP/WS is readable by anything on the phone that can observe loopback
 * (a rooted device, ADB, a privileged app), and a page-level attacker that reaches
 * the port would see keystrokes, shell output, file paths and file bytes. So the
 * channel is encrypted above the transport: ECDH for the key, AES-256-GCM for the
 * data, and the device's hardware-backed identity key to prove who the peer is.
 *
 * ## What each side proves
 *
 * - The **device** signs a transcript that contains the browser's *ephemeral* public
 *   key, so a recorded handshake cannot be replayed to a new client and a process
 *   that hijacks port 8765 cannot answer: it does not hold the device key.
 * - The **browser** proves itself by putting the lease *inside* the first sealed
 *   message. The lease never travels in the clear, and the device only acts on a
 *   request whose lease verifies.
 *
 * ## What it does not do
 *
 * It does not protect against a compromised device or a malicious server that mints
 * a lease naming its own key (the same limit a certificate authority has). It does
 * not replace the lease: authorization is still the server's decision.
 */
object LocalChannel {
    /** Wire version. A peer that does not send this is refused, not guessed at. */
    const val VERSION = 1

    /** Domain separator, so these signatures can never be replayed as another kind. */
    private const val DOMAIN = "vyzorix-local-channel-v1"

    const val TRANSPORT_HTTP = "http"
    const val TRANSPORT_WS = "ws"

    private const val CURVE = "secp256r1"
    private const val TAG_BITS = 128
    private const val NONCE_BYTES = 12
    private const val MESSAGE_ID_BYTES = 16

    /** Envelope layout: version(1) | messageId(16) | nonce(12) | ciphertext+tag. */
    private const val ENVELOPE_HEADER = 1 + MESSAGE_ID_BYTES + NONCE_BYTES

    private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder()

    /**
     * The string the device signs and the console verifies.
     *
     * It is built from the *encoded* values that crossed the wire, so the two sides
     * cannot disagree about padding or encoding, and it names both ephemeral keys:
     * the client's is what makes each handshake unique.
     */
    fun transcript(
        deviceId: String,
        clientPublicKey: String,
        devicePublicKey: String,
        nonce: String,
    ): String = "$DOMAIN|$deviceId|$clientPublicKey|$devicePublicKey|$nonce"

    /** Generates the device's ephemeral P-256 keypair for one handshake. */
    fun generateEphemeral(): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec(CURVE))
            }.generateKeyPair()

    /** SPKI DER of a public key, base64url — the shape both sides exchange. */
    fun encodePublicKey(key: PublicKey): String = urlEncoder.encodeToString(key.encoded)

    /** Parses a peer's SPKI DER public key. Throws on anything that is not P-256. */
    fun decodePublicKey(encoded: String): PublicKey {
        val der =
            try {
                urlDecoder.decode(encoded)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("public key is not base64url", e)
            }

        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        require(
            key is java.security.interfaces.ECPublicKey && key.params.curve.field.fieldSize == 256,
        ) {
            "peer key is not P-256"
        }

        return key
    }

    /** ECDH shared secret (the 32-byte x-coordinate), as WebCrypto's deriveBits yields. */
    fun agree(
        privateKey: java.security.PrivateKey,
        peerPublicKey: PublicKey,
    ): ByteArray =
        KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(peerPublicKey, true)
            generateSecret()
        }

    /** Derives the four AES-256 keys: one pair per transport, each direction separate. */
    fun deriveKeys(
        shared: ByteArray,
        transcript: String,
    ): ChannelKeys {
        val salt =
            MessageDigest
                .getInstance(
                    "SHA-256",
                ).digest(transcript.toByteArray(Charsets.UTF_8))

        fun key(label: String) =
            hkdfSha256(shared, salt, "$DOMAIN $label".toByteArray(Charsets.UTF_8), 32)

        return ChannelKeys(
            httpToDevice = key("$TRANSPORT_HTTP c2s"),
            httpToConsole = key("$TRANSPORT_HTTP s2c"),
            wsToDevice = key("$TRANSPORT_WS c2s"),
            wsToConsole = key("$TRANSPORT_WS s2c"),
        )
    }

    /** base64url (unpadded) SHA-256 over the SPKI DER of a PEM public key. */
    fun fingerprint(publicKeyPem: String): String {
        val der = pemToDer(publicKeyPem)

        return urlEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(der))
    }

    /** The DER bytes inside a PEM block, so a fingerprint is over the key, not the text. */
    fun pemToDer(pem: String): ByteArray {
        val body =
            pem
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("-----") }
                .joinToString("")

        return Base64.getDecoder().decode(body)
    }

    /**
     * Signs a transcript with the device identity key and returns base64url of the
     * raw `r||s` pair.
     *
     * `DeviceSigner.sign` yields ASN.1 DER, which is what every server-side verifier
     * expects, but WebCrypto's ECDSA verify takes the fixed-width `r||s` form. The
     * conversion happens here, on the device, so the browser needs no DER parser.
     */
    fun signTranscript(
        signer: DeviceSigner,
        transcript: String,
    ): String =
        urlEncoder.encodeToString(derToRaw(Base64.getDecoder().decode(signer.sign(transcript))))

    /** DER `SEQUENCE { INTEGER r, INTEGER s }` -> 64-byte `r||s`, zero-padded. */
    fun derToRaw(der: ByteArray): ByteArray {
        var index = 0
        require(der.size > 2 && der[index] == 0x30.toByte()) { "signature is not a DER sequence" }
        index++

        // A long-form sequence length is length-of-length bytes after the marker; we
        // only ever see the short form from our own signer, so anything else is a
        // malformed signature rather than something to guess at.
        val sequenceLength = der[index].toInt() and 0xFF
        require(sequenceLength and 0x80 == 0) { "signature uses an unsupported DER length form" }
        index++

        fun readInteger(): ByteArray {
            require(index < der.size && der[index] == 0x02.toByte()) { "expected a DER integer" }
            index++
            require(index < der.size) { "DER integer length is truncated" }
            val length = der[index].toInt() and 0xFF
            require(length in 1..33) { "DER integer length $length is out of range" }
            index++
            require(index + length <= der.size) { "DER integer is truncated" }

            val value = der.copyOfRange(index, index + length)
            index += length

            // Strip the sign-padding byte and left-pad to 32 bytes. Anything that
            // does not fit is a signature this curve cannot have produced.
            val stripped =
                if (value.size > 32 &&
                    value[0] == 0.toByte()
                ) {
                    value.copyOfRange(1, value.size)
                } else {
                    value
                }
            require(stripped.size <= 32) { "DER integer does not fit in 32 bytes" }

            return ByteArray(32).also { stripped.copyInto(it, 32 - stripped.size) }
        }

        val r = readInteger()
        val s = readInteger()

        return r + s
    }

    /** RFC 5869 HKDF-Expand over a single SHA-256 block (enough for a 32-byte key). */
    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01)
        val block = mac.doFinal()

        return block.copyOf(length)
    }

    internal fun envelopeHeaderSize(): Int = ENVELOPE_HEADER

    internal fun newMessageId(random: SecureRandom): ByteArray =
        ByteArray(MESSAGE_ID_BYTES).also(random::nextBytes)

    internal fun newNonce(random: SecureRandom): ByteArray =
        ByteArray(NONCE_BYTES).also(random::nextBytes)

    internal fun tagBits(): Int = TAG_BITS

    internal fun encode(value: ByteArray): String = urlEncoder.encodeToString(value)
}

/**
 * The four keys one handshake produces.
 *
 * A key pair per transport rather than one pair for everything: HTTP requests are
 * concurrent and independently authenticated, WS frames are ordered and long-lived,
 * and keeping them apart means a message id used on one can never collide with, or
 * be replayed on, the other.
 */
data class ChannelKeys(
    val httpToDevice: ByteArray,
    val httpToConsole: ByteArray,
    val wsToDevice: ByteArray,
    val wsToConsole: ByteArray,
) {
    /** The device's view of one transport: it seals console-bound, opens console-sent. */
    fun deviceChannel(transport: String): SecureChannel =
        when (transport) {
            LocalChannel.TRANSPORT_HTTP ->
                SecureChannel(
                    sendKey = httpToConsole,
                    receiveKey = httpToDevice,
                    sendDirection = SecureChannel.DEVICE_TO_CONSOLE,
                    receiveDirection = SecureChannel.CONSOLE_TO_DEVICE,
                )
            LocalChannel.TRANSPORT_WS ->
                SecureChannel(
                    sendKey = wsToConsole,
                    receiveKey = wsToDevice,
                    sendDirection = SecureChannel.DEVICE_TO_CONSOLE,
                    receiveDirection = SecureChannel.CONSOLE_TO_DEVICE,
                )
            else -> throw IllegalArgumentException("unknown transport: $transport")
        }

    /** The console's view: the mirror image, used by tests and by the protocol's symmetry. */
    fun consoleChannel(transport: String): SecureChannel =
        when (transport) {
            LocalChannel.TRANSPORT_HTTP ->
                SecureChannel(
                    sendKey = httpToDevice,
                    receiveKey = httpToConsole,
                    sendDirection = SecureChannel.CONSOLE_TO_DEVICE,
                    receiveDirection = SecureChannel.DEVICE_TO_CONSOLE,
                )
            LocalChannel.TRANSPORT_WS ->
                SecureChannel(
                    sendKey = wsToDevice,
                    receiveKey = wsToConsole,
                    sendDirection = SecureChannel.CONSOLE_TO_DEVICE,
                    receiveDirection = SecureChannel.DEVICE_TO_CONSOLE,
                )
            else -> throw IllegalArgumentException("unknown transport: $transport")
        }
}

/**
 * One direction-pair of an encrypted transport.
 *
 * Every message is independently sealed: a fresh 12-byte nonce, AES-256-GCM, and an
 * envelope that carries a random 128-bit message id in the additional data. The
 * receiver refuses an id it has already accepted, so a captured request cannot be
 * replayed, and the direction byte keeps a device-bound message from being reflected
 * back as console-bound.
 */
class SecureChannel(
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    private val sendDirection: Byte,
    private val receiveDirection: Byte,
    private val random: SecureRandom = SecureRandom(),
) {
    private val seen = LinkedHashSet<String>()
    private val lock = Any()

    /** Seals a plaintext message into a self-describing envelope. */
    fun seal(plaintext: ByteArray): ByteArray {
        val messageId = LocalChannel.newMessageId(random)
        val nonce = LocalChannel.newNonce(random)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sendKey, "AES"),
            GCMParameterSpec(LocalChannel.tagBits(), nonce),
        )
        cipher.updateAAD(additionalData(messageId, sendDirection))
        val sealed = cipher.doFinal(plaintext)

        return byteArrayOf(LocalChannel.VERSION.toByte()) + messageId + nonce + sealed
    }

    /**
     * Opens an envelope, or returns null when it is malformed, unauthenticated,
     * from the wrong direction, or a replay. A null is always a refusal: the caller
     * must not fall back to treating the bytes as plaintext.
     */
    fun open(envelope: ByteArray): ByteArray? {
        val header = LocalChannel.envelopeHeaderSize()
        if (envelope.size <= header) return null
        if (envelope[0].toInt() != LocalChannel.VERSION) return null

        val messageId = envelope.copyOfRange(1, 17)
        val nonce = envelope.copyOfRange(17, 17 + 12)
        val sealed = envelope.copyOfRange(header, envelope.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(receiveKey, "AES"),
            GCMParameterSpec(LocalChannel.tagBits(), nonce),
        )
        cipher.updateAAD(additionalData(messageId, receiveDirection))

        val plaintext =
            try {
                cipher.doFinal(sealed)
            } catch (t: Throwable) {
                return null
            }

        val id = LocalChannel.encode(messageId)
        synchronized(lock) {
            if (!seen.add(id)) return null
            if (seen.size > MAX_SEEN) {
                val oldest = seen.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                }
            }
        }

        return plaintext
    }

    private fun additionalData(
        messageId: ByteArray,
        direction: Byte,
    ): ByteArray = byteArrayOf(LocalChannel.VERSION.toByte(), direction) + messageId

    companion object {
        /** Direction bytes in the additional data, so a frame cannot be reflected. */
        const val CONSOLE_TO_DEVICE: Byte = 1
        const val DEVICE_TO_CONSOLE: Byte = 2

        /** Bounded replay window: enough for a long session, small enough to forget. */
        private const val MAX_SEEN = 4096
    }
}
