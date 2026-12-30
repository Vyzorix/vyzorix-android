package com.vyzorix.container.adb

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The adb identity: the blob adbd stores, and the PEM the container's adb reads.
 *
 * <p>The blob is AOSP's `RSAPublicKey` — `modulus_size_words`, `n0inv`, `modulus`, `rr`,
 * `exponent`, all little-endian, 524 bytes before base64. A wrong field width or endianness pairs
 * and then fails every later connection, so the shape is pinned here.
 */
@RunWith(AndroidJUnit4::class)
class AdbPairingKeyTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun thePublicKeyBlobIsTheShapeAdbdExpects() {
        val key = AdbPairingKey.get(context)
        val line = key.publicKeyLine
        val blob = Base64.getDecoder().decode(line.substringBefore(' '))

        assertEquals("RSAPublicKey blob size", 4 + 4 + 256 + 256 + 4, blob.size)
        assertTrue("the name is part of the line", line.substringAfter(' ').startsWith("vyzorix@"))
        assertEquals("modulus_size_words", 64, blob[0].toInt() and 0xff)
        assertEquals(0, blob[1].toInt())
        assertEquals("exponent low byte", 0x01, blob[blob.size - 4].toInt() and 0xff)
        assertEquals(0x00, blob[blob.size - 3].toInt())
        assertEquals(0x01, blob[blob.size - 2].toInt() and 0xff)
        assertEquals(0x00, blob[blob.size - 1].toInt())
    }

    @Test
    fun thePrivateHalfIsAPKCS8Pem() {
        val pem = AdbPairingKey.get(context).privateKeyPem
        assertTrue(pem.startsWith("-----BEGIN PRIVATE KEY-----"))
        assertTrue(pem.trimEnd().endsWith("-----END PRIVATE KEY-----"))
        val body = pem.lines().filter { !it.startsWith("-----") }.joinToString("")
        assertTrue("PKCS#8 DER of a 2048-bit key", Base64.getDecoder().decode(body).size > 1200)
    }

    @Test
    fun theIdentityIsStableAcrossReads() {
        // adbd remembers the public half; a regenerated key would silently unpair the device.
        assertEquals(
            AdbPairingKey.get(context).publicKeyLine,
            AdbPairingKey.get(context).publicKeyLine,
        )
    }
}
