package com.vyzorix.container.adb

import android.content.Context
import android.util.Base64
import android.util.Log
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * The adb identity the pairing registers.
 *
 * <p>adbd remembers the public half, so the key is generated once and kept: regenerating it would
 * silently invalidate a pairing that already happened. The private half never leaves the process
 * except as the PEM the container's `adb` reads.
 */
class AdbPairingKey private constructor(
    private val privateKey: java.security.PrivateKey,
    val publicKey: RSAPublicKey,
    val name: String,
) {
    /** This key as adbd expects it inside the encrypted peer info. */
    val adbPublicKey: ByteArray by lazy { publicKey.adbEncoded(name) }

    /** PKCS#8 PEM, the private half in the form `adb` reads as `~/.android/adbkey`. */
    val privateKeyPem: String by lazy {
        val encoded = Base64.encodeToString(privateKey.encoded, Base64.NO_WRAP)
        buildString {
            append("-----BEGIN PRIVATE KEY-----\n")
            encoded.chunked(64).forEach { append(it).append('\n') }
            append("-----END PRIVATE KEY-----\n")
        }
    }

    /**
     * The `adbkey.pub` line: the text form of [adbPublicKey], which is already
     * `<base64 blob> <name>`. Encoding it again — which this did — produced a file `adb` cannot
     * parse, so a pairing would succeed and every later connection would be unauthorised.
     */
    val publicKeyLine: String by lazy { String(adbPublicKey, Charsets.UTF_8) }

    /**
     * A trust-all context: adbd's pairing certificate is self-signed by design and SPAKE2 is the
     * authentication, so verifying a certificate nobody signs would only reject the peer.
     */
    val sslContext: SSLContext by lazy {
        val trustAll =
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), java.security.SecureRandom())
        }
    }

    companion object {
        private const val TAG = "AdbPairingKey"
        private const val PREFS = "adb_pairing"
        private const val KEY_PRIVATE = "private_pkcs8"
        private const val KEY_NAME = "name"
        private const val KEY_EXPONENT = "public_exponent"

        /** The stored identity, generated on first use. */
        @Synchronized
        fun get(context: Context): AdbPairingKey {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val storedName = prefs.getString(KEY_NAME, null)
            val storedKey = prefs.getString(KEY_PRIVATE, null)
            // RSAPrivateKey carries the modulus but not the public exponent, so it is stored beside
            // the key rather than guessed.
            val exponent = BigInteger.valueOf(prefs.getInt(KEY_EXPONENT, 65537).toLong())
            if (storedName != null && storedKey != null) {
                runCatching {
                        val key =
                            KeyFactory.getInstance("RSA")
                                .generatePrivate(PKCS8EncodedKeySpec(Base64.decode(storedKey, Base64.NO_WRAP)))
                                as java.security.interfaces.RSAPrivateKey
                        val public =
                            KeyFactory.getInstance("RSA")
                                .generatePublic(RSAPublicKeySpec(key.modulus, exponent))
                                as RSAPublicKey

                        return AdbPairingKey(key, public, storedName)
                    }
                    .onFailure { Log.w(TAG, "stored key unusable; generating a new one", it) }
            }

            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            val pair = generator.generateKeyPair()
            val name = "vyzorix@" + android.os.Build.MODEL.replace(' ', '-')
            prefs.edit()
                .putString(KEY_NAME, name)
                .putString(KEY_PRIVATE, Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP))
                .putInt(KEY_EXPONENT, (pair.public as RSAPublicKey).publicExponent.toInt())
                .apply()

            return AdbPairingKey(pair.private, pair.public as RSAPublicKey, name)
        }

        /**
         * The adb public-key blob: `modulus_size_words`, `n0inv`, `modulus`, `rr`, `exponent`,
         * all little-endian, base64'd and followed by the name — AOSP's `android_pubkey.c`.
         */
        private fun RSAPublicKey.adbEncoded(name: String): ByteArray {
            val r32 = BigInteger.ZERO.setBit(32)
            val n0inv = modulus.remainder(r32).modInverse(r32).negate()
            val r = BigInteger.ZERO.setBit(MODULUS_SIZE * 8)
            val rr = r.modPow(BigInteger.valueOf(2), modulus)

            val buffer = ByteBuffer.allocate(BLOB_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(MODULUS_SIZE_WORDS)
            buffer.putInt(n0inv.toInt())
            modulus.toWords().forEach { buffer.putInt(it) }
            rr.toWords().forEach { buffer.putInt(it) }
            buffer.putInt(publicExponent.toInt())

            return Base64.encodeToString(buffer.array(), Base64.NO_WRAP).toByteArray() +
                (" " + name).toByteArray()
        }

        private fun BigInteger.toWords(): List<Int> {
            val bytes = ByteArray(MODULUS_SIZE)
            val raw = toByteArray().takeLast(MODULUS_SIZE).toByteArray()
            raw.copyInto(bytes, MODULUS_SIZE - raw.size)

            return (MODULUS_SIZE - 4 downTo 0 step 4).map { offset ->
                ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
            }
        }

        private const val MODULUS_SIZE = 256
        private const val MODULUS_SIZE_WORDS = MODULUS_SIZE / 4
        private const val BLOB_SIZE = 4 + 4 + MODULUS_SIZE + MODULUS_SIZE + 4
    }
}
