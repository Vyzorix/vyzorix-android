package com.vyzorix.container.runtime

import android.content.Context
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Discovery against a real advertisement.
 *
 * <p>Wireless debugging publishes `_adb-tls-connect._tcp` on the device's own mDNS as soon as it is
 * on. That makes the port readable without a pairing dialog, so this is the one part of the flow a
 * test can assert end to end: the advertisement exists, and our resolver finds it.
 */
@RunWith(AndroidJUnit4::class)
class AdbMdnsAdvertisingTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun theConnectPortIsDiscoveredWhenWirelessDebuggingIsOn() {
        val enabled =
            runCatching {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)
            }
                .getOrDefault(0)
        assumeTrue("wireless debugging is off on this device", enabled == 1)

        val port = AdbMdnsDiscovery.port(context, AdbMdnsDiscovery.TLS_CONNECT, 8_000)

        assertNotNull("no _adb-tls-connect advertisement resolved", port)
        assert(port!! > 0)
    }
}
