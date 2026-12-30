package com.vyzorix.container.adb

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The pairing crypto, exercised against itself on a device.
 *
 * <p>SPAKE2 is the piece that cannot be checked by reading it: two parties holding the same
 * password must derive the same key, and two holding different ones must not. Running both roles
 * here makes that checkable on any device, without a phone showing a pairing code.
 */
@RunWith(AndroidJUnit4::class)
class PairingSpake2Test {
    private val password = "123456".toByteArray() + ByteArray(64) { it.toByte() }

    @Test
    fun theVendoredCryptoIsPresent() {
        assertTrue("shim unavailable: " + PairingSpake2.diagnostics(), PairingSpake2.available())
    }

    @Test
    fun clientAndServerDeriveTheSameKey() {
        val client = PairingSpake2.session(password, true)
        val server = PairingSpake2.session(password, false)
        assertNotNull("client session", client)
        assertNotNull("server session", server)

        try {
            assertFalse("our message must not be empty", client!!.message().isEmpty())
            assertTrue("client rejected the server message", client.process(server!!.message()))
            assertTrue("server rejected the client message", server.process(client.message()))

            // AES-CTR is its own inverse, so the server's cipher undoes the client's.
            val plain = "vyzorix pairing self-test".toByteArray()
            val sealed = client.cipher(plain)
            assertNotNull("client could not encrypt", sealed)
            assertArrayEquals("the two sides disagree on the key", plain, server.cipher(sealed!!))
        } finally {
            client?.close()
            server?.close()
        }
    }

    @Test
    fun differentPasswordsDeriveDifferentKeys() {
        // SPAKE2 completes for any password; the confirmation is the key being equal. What must
        // never happen is two different codes producing a key that agrees, so the assertion is on
        // the ciphertext, not on process() returning false.
        val client = PairingSpake2.session(password, true)
        val server = PairingSpake2.session("654321".toByteArray() + ByteArray(64), false)
        assertNotNull(client)
        assertNotNull(server)

        try {
            client!!.process(server!!.message())
            server.process(client.message())

            val plain = "vyzorix pairing self-test".toByteArray()
            val sealed = client.cipher(plain)
            assertNotNull("client could not encrypt", sealed)
            assertFalse(
                "two different codes must not produce the same key",
                plain.contentEquals(server.cipher(sealed!!)),
            )
        } finally {
            client?.close()
            server?.close()
        }
    }
}
