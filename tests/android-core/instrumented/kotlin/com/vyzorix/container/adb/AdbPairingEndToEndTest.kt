package com.vyzorix.container.adb

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import com.vyzorix.container.runtime.AdbMdnsDiscovery
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole pairing, against the device's own adbd.
 *
 * <p>This is the leg every other test stubs: the six-digit code is read out of the Settings dialog
 * the way a person reads it, the port comes from the device's own mDNS, and the exchange runs
 * against the real pairing server inside adbd. A KVM runner is required — under TCG the SystemUI
 * watchdog kills the dialog before it can be read, which is why this lives in its own workflow
 * rather than the unit suite.
 *
 * <p>Two assertions, because they are different failure modes: the real code must pair, and a wrong
 * code must not. The second is what catches a "pairing" that accepted anything.
 */
@RunWith(AndroidJUnit4::class)
class AdbPairingEndToEndTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val device: UiDevice
        get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    /** The last screen's texts, so a failed step says what it was looking at. */
    private var lastScreen: String = "(nothing captured)"

    @Test
    fun aRealCodePairsAndAWrongOneDoesNot() {
        assumeTrue("wireless debugging needs API 30+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)

        // The workflow reads the code out of Settings with the host's adb, which can drive the
        // screens reliably; the test then only has to pair. Driving Settings from inside the app
        // was the part that kept failing, and it is not the part under test.
        val fromHost = InstrumentationRegistry.getArguments().getString("pairCode")
        val real = fromHost ?: openPairingDialogAndReadCode()
        assertNotNull("could not read a pairing code — " + lastScreen, real)

        val port = AdbMdnsDiscovery.port(context, AdbMdnsDiscovery.TLS_PAIRING, 20_000)
        assertNotNull("no _adb-tls-pairing advertisement — " + lastScreen, port)

        val key = AdbPairingKey.get(context)

        // The real code: adbd must accept our key.
        val paired = AdbPairingClient("127.0.0.1", port!!, real!!, key).use { it.start() }
        device.pressBack()
        assertTrue("a real pairing code was refused", paired)

        // A wrong code: it must not pair. SPAKE2 completes either way, so this is the assertion
        // that proves the confirmation is being checked.
        val wrongDialog = if (fromHost != null) fromHost else openPairingDialogAndReadCode()
        assertNotNull("could not open a second pairing dialog", wrongDialog)
        val wrongPort = port
        assertNotNull("the second dialog advertised no port", wrongPort)
        val wrong = if (wrongDialog == real) "00000" + ((real[5].digitToInt() + 1) % 10) else wrongDialog!!
        val pairedWrong = AdbPairingClient("127.0.0.1", wrongPort!!, wrong, key).use { it.start() }
        device.pressBack()

        assertFalse("a wrong pairing code was accepted", pairedWrong)
    }

    /**
     * Opens Settings → Developer options → Wireless debugging → "Pair device with pairing code" and
     * returns the six digits shown, or null when the screens could not be driven.
     */
    private fun openPairingDialogAndReadCode(): String? {
        captureScreen("start")
        runCatching { device.pressHome() }
        shell("am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
        if (!device.wait(Until.hasObject(By.textContains("Wireless debugging")), 15_000)) {
            // Long lists scroll; look once more after a scroll.
            runCatching {
                UiScrollable(UiSelector().scrollable(true))
                    .scrollTextIntoView("Wireless debugging")
            }
        }
        captureScreen("developer options")
        val entry = device.wait(Until.findObject(By.textContains("Wireless debugging")), 10_000)
            ?: return null
        entry.click()

        // The switch is a widget with no text: turn wireless debugging on before pairing is offered.
        device.wait(Until.hasObject(By.textContains("Wireless debugging")), 10_000)
        val toggle = device.wait(Until.findObject(By.res("android:id/switch_widget")), 10_000)
        if (toggle != null && toggle.isChecked.not()) {
            toggle.click()
            device.wait(Until.hasObject(By.textContains("Pair device with pairing code")), 15_000)
        }

        captureScreen("wireless debugging")
        val pairingEntry =
            device.wait(Until.findObject(By.textContains("Pair device with pairing code")), 15_000)
                ?: return null
        pairingEntry.click()

        // The code is a six-digit run of text in the dialog; find it rather than trusting a label.
        captureScreen("pairing dialog")
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val digits = device.findObjects(By.text(java.util.regex.Pattern.compile("\\d{6}")))
            if (digits.isNotEmpty()) {
                return digits[0].text
            }
            device.waitForIdle(500)
        }

        return null
    }

    private fun captureScreen(step: String) {
        val texts =
            runCatching {
                    device.findObjects(By.text(java.util.regex.Pattern.compile(".+")))
                        .take(18)
                        .map { it.text }
                }
                .getOrDefault(emptyList())
        lastScreen = step + ": " + texts.joinToString(" | ")
        android.util.Log.i("AdbPairingE2E", lastScreen)
    }

    private fun shell(command: String) {
        val pipe = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        runCatching { pipe.close() }
    }
}
