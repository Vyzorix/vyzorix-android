package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The discovery that removes the port from the user's side, exercised on a device.
 *
 * <p>A platform without Wireless debugging advertises nothing, so the honest expectation here is
 * "no port, and no hang": the call must return inside its timeout and must not throw, because the
 * provisioner treats null as "fall back to the adb binary" and an exception there would fail the
 * whole enable with a stack trace instead of the useful path.
 */
@RunWith(AndroidJUnit4::class)
class AdbMdnsDiscoveryTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun timed(service: String): Pair<Int?, Long> {
        val started = System.currentTimeMillis()
        val port = AdbMdnsDiscovery.port(context, service, TIMEOUT_MS)

        return port to (System.currentTimeMillis() - started)
    }

    @Test
    fun anAbsentPairingServiceReturnsNullInsideTheTimeout() {
        val (port, took) = timed(AdbMdnsDiscovery.TLS_PAIRING)
        assertNull("nothing should be advertised on this device", port)
        assertTrue("the timeout was not honoured: $took ms", took < TIMEOUT_MS * 4)
    }

    @Test
    fun anAbsentConnectServiceReturnsNullInsideTheTimeout() {
        val (port, took) = timed(AdbMdnsDiscovery.TLS_CONNECT)
        assertNull("nothing should be advertised on this device", port)
        assertTrue("the timeout was not honoured: $took ms", took < TIMEOUT_MS * 4)
    }

    @Test
    fun anUnknownServiceTypeIsNotFatal() {
        val (port, _) = timed("_vyzorix-does-not-exist._tcp")
        assertNull(port)
    }

    private companion object {
        const val TIMEOUT_MS = 1_500L
    }
}
