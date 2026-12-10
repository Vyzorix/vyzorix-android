@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.local

import com.vyzorix.connector.identity.DeviceSigner
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The channel primitives, checked against the standards they claim to implement.
 *
 * The point of pinning HKDF to RFC 5869 and the AEAD to round-trip/tamper cases is
 * that the browser implements the same primitives in WebCrypto: if this side
 * follows the standard exactly, the two sides agree without a shared code path.
 */
class LocalChannelTest {
    /** A real ECDSA signer, so signatures can be verified rather than assumed. */
    private class TestDeviceSigner : DeviceSigner {
        val keyPair: KeyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply {
                    initialize(ECGenParameterSpec("secp256r1"))
                }.generateKeyPair()

        override fun publicKeyPem(): String =
            buildString {
                append("-----BEGIN PUBLIC KEY-----\n")
                append(
                    Base64
                        .getEncoder()
                        .encodeToString(keyPair.public.encoded)
                        .chunked(64)
                        .joinToString("\n"),
                )
                append("\n-----END PUBLIC KEY-----\n")
            }

        override fun sign(
            message: String,
            urlSafe: Boolean,
        ): String {
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(keyPair.private)
            signer.update(message.toByteArray(Charsets.UTF_8))

            return Base64.getEncoder().encodeToString(signer.sign())
        }
    }

    @Test
    fun `hkdf matches RFC 5869 appendix A1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val info = ByteArray(10) { (0xf0 + it).toByte() }

        val okm = LocalChannel.hkdfSha256(ikm, salt, info, 32)

        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf",
            okm.joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun `a der signature converts to the raw form webcrypto verifies`() {
        val signer = TestDeviceSigner()
        val message = "vyzorix-local-channel-v1|device-1|a|b|c"

        val raw = LocalChannel.derToRaw(Base64.getDecoder().decode(signer.sign(message)))

        assertEquals(64, raw.size)

        // Rebuild DER from r||s and verify, which proves the conversion is lossless.
        val r = BigInteger(1, raw.copyOfRange(0, 32))
        val s = BigInteger(1, raw.copyOfRange(32, 64))
        val der = derOf(r, s)
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(signer.keyPair.public)
        verifier.update(message.toByteArray(Charsets.UTF_8))
        assertTrue(verifier.verify(der))
    }

    @Test
    fun `the fingerprint is over the key and stable across pem formatting`() {
        val signer = TestDeviceSigner()

        val fingerprint = LocalChannel.fingerprint(signer.publicKeyPem())
        val reformatted = LocalChannel.fingerprint(signer.publicKeyPem().replace("\n", "\r\n"))

        assertEquals(fingerprint, reformatted)
        assertFalse(fingerprint.contains("="))
        assertFalse(fingerprint.contains("/"))
    }

    @Test
    fun `the transcript names both ephemeral keys`() {
        assertEquals(
            "vyzorix-local-channel-v1|device-1|client-key|device-key|nonce",
            LocalChannel.transcript("device-1", "client-key", "device-key", "nonce"),
        )
    }

    @Test
    fun `both sides derive the same keys and the channel round-trips`() {
        val browser = LocalChannel.generateEphemeral()
        val device = LocalChannel.generateEphemeral()
        val transcript =
            LocalChannel.transcript(
                "device-1",
                LocalChannel.encodePublicKey(browser.public),
                LocalChannel.encodePublicKey(device.public),
                "nonce-1",
            )

        val consoleKeys =
            LocalChannel.deriveKeys(
                LocalChannel.agree(browser.private, device.public),
                transcript,
            )
        val deviceKeys =
            LocalChannel.deriveKeys(
                LocalChannel.agree(device.private, browser.public),
                transcript,
            )

        val message = "hello from the console".toByteArray()
        val sealed = consoleKeys.consoleChannel(LocalChannel.TRANSPORT_HTTP).seal(message)
        assertArrayEquals(
            message,
            deviceKeys.deviceChannel(LocalChannel.TRANSPORT_HTTP).open(sealed),
        )

        val reply = "hello from the device".toByteArray()
        val sealedReply = deviceKeys.deviceChannel(LocalChannel.TRANSPORT_HTTP).seal(reply)
        assertArrayEquals(
            reply,
            consoleKeys.consoleChannel(LocalChannel.TRANSPORT_HTTP).open(sealedReply),
        )
    }

    @Test
    fun `a tampered envelope does not open`() {
        val keys = LocalChannel.deriveKeys(ByteArray(32) { it.toByte() }, "transcript")
        val sealed = keys.consoleChannel(LocalChannel.TRANSPORT_HTTP).seal("write".toByteArray())
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 0xff).toByte()

        assertNull(keys.deviceChannel(LocalChannel.TRANSPORT_HTTP).open(sealed))
    }

    @Test
    fun `a replayed envelope is refused`() {
        val keys = LocalChannel.deriveKeys(ByteArray(32) { it.toByte() }, "transcript")
        val device = keys.deviceChannel(LocalChannel.TRANSPORT_WS)
        val sealed = keys.consoleChannel(LocalChannel.TRANSPORT_WS).seal("write".toByteArray())

        assertNotNull(device.open(sealed))
        assertNull(device.open(sealed))
    }

    @Test
    fun `an envelope from the wrong direction is refused`() {
        val keys = LocalChannel.deriveKeys(ByteArray(32) { it.toByte() }, "transcript")
        // Sealed by the device side, then offered back to the device side.
        val sealed = keys.deviceChannel(LocalChannel.TRANSPORT_HTTP).seal("nope".toByteArray())

        assertNull(keys.deviceChannel(LocalChannel.TRANSPORT_HTTP).open(sealed))
    }

    @Test
    fun `a transport's messages do not open on the other transport`() {
        val keys = LocalChannel.deriveKeys(ByteArray(32) { it.toByte() }, "transcript")
        val sealed = keys.consoleChannel(LocalChannel.TRANSPORT_HTTP).seal("write".toByteArray())

        assertNull(keys.deviceChannel(LocalChannel.TRANSPORT_WS).open(sealed))
    }

    @Test
    fun `the device signature over a handshake transcript verifies`() {
        val signer = TestDeviceSigner()
        val browser = LocalChannel.generateEphemeral()
        val device = LocalChannel.generateEphemeral()
        val transcript =
            LocalChannel.transcript(
                "device-1",
                LocalChannel.encodePublicKey(browser.public),
                LocalChannel.encodePublicKey(device.public),
                "nonce-1",
            )

        val raw = Base64.getUrlDecoder().decode(LocalChannel.signTranscript(signer, transcript))

        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(signer.keyPair.public)
        verifier.update(transcript.toByteArray(Charsets.UTF_8))
        assertTrue(
            verifier.verify(
                derOf(
                    BigInteger(1, raw.copyOfRange(0, 32)),
                    BigInteger(1, raw.copyOfRange(32, 64)),
                ),
            ),
        )
    }

    @Test
    fun `a malformed DER signature is refused, not crashed on`() {
        // Every one of these would previously have thrown an index error or copied
        // out of bounds; each must be a clean refusal.
        val cases =
            listOf(
                ByteArray(0),
                byteArrayOf(0x30, 0x00),
                byteArrayOf(0x31, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01), // not a sequence
                byteArrayOf(0x30, 0x06, 0x02, 0x21, 0x01), // integer length past the end
                byteArrayOf(0x30, 0x06, 0x02, 0x00, 0x02, 0x01, 0x01), // zero-length integer
            )

        for (der in cases) {
            val refused =
                try {
                    LocalChannel.derToRaw(der)
                    false
                } catch (t: IllegalArgumentException) {
                    true
                }
            assertTrue("expected a refusal for ${der.size} bytes", refused)
        }
    }

    @Test
    fun `a non-P256 peer key is refused`() {
        val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(other.public.encoded)

        val refused =
            try {
                LocalChannel.decodePublicKey(encoded)
                false
            } catch (t: Throwable) {
                true
            }
        assertTrue(refused)
    }

    /** DER `SEQUENCE { INTEGER r, INTEGER s }`, the inverse of `derToRaw`. */
    private fun derOf(
        r: BigInteger,
        s: BigInteger,
    ): ByteArray {
        fun integer(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()

            return byteArrayOf(0x02) + byteArrayOf(bytes.size.toByte()) + bytes
        }

        val body = integer(r) + integer(s)

        return byteArrayOf(0x30) + byteArrayOf(body.size.toByte()) + body
    }
}
