package com.vyzorix.screens

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The helper link is sealed with AES-256-GCM. The three properties that matter:
 * a round trip works, a wrong key never opens, and a flipped byte never opens.
 */
class HelperSealTest {
    @Test
    fun `round trips`() {
        val key = HelperSeal.newKey()
        val plaintext = "{\"cmd\":\"hello\"}".toByteArray()

        val envelope = HelperSeal.seal(key, plaintext)

        assertFalse(
            "the envelope must not contain the plaintext",
            envelope.contentEquals(plaintext),
        )
        assertArrayEquals(plaintext, HelperSeal.open(key, envelope))
    }

    @Test
    fun `a wrong key fails closed`() {
        val envelope = HelperSeal.seal(HelperSeal.newKey(), "secret".toByteArray())

        assertNull(HelperSeal.open(HelperSeal.newKey(), envelope))
    }

    @Test
    fun `a tampered envelope fails closed`() {
        val key = HelperSeal.newKey()
        val envelope = HelperSeal.seal(key, "secret".toByteArray())
        envelope[envelope.size - 1] = (envelope[envelope.size - 1].toInt() xor 1).toByte()

        assertNull(HelperSeal.open(key, envelope))
    }

    @Test
    fun `hex round trips and rejects a short key`() {
        val key = HelperSeal.newKey()

        assertArrayEquals(key, HelperSeal.fromHex(HelperSeal.hex(key)))
        assertNull(HelperSeal.fromHex("00"))
    }
}
