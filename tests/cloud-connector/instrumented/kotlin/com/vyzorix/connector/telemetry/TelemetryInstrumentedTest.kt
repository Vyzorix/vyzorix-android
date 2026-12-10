@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.telemetry

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The telemetry path on a real device: the platform facts and the frame they become.
 *
 * The unit tests prove the frame shape with a synthetic source; this proves the half
 * they cannot — that [DeviceTelemetrySource] reads what the platform actually
 * reports, and that the reading survives the trip to the wire. It is instrumented
 * because it touches `SystemClock` and `BatteryManager`, which do not exist on the
 * JVM.
 */
@RunWith(AndroidJUnit4::class)
class TelemetryInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun parse(frame: String): JsonObject = Json.parseToJsonElement(frame) as JsonObject

    private fun JsonObject.number(name: String): Double =
        (get(name) as JsonPrimitive).content.toDouble()

    private fun JsonObject.string(name: String): String = (get(name) as JsonPrimitive).content

    @Test
    fun thePlatformSourceReadsUptimeInSeconds() {
        val sample = DeviceTelemetrySource(context).sample()

        // The device has been up for at least a moment, and the reading is seconds:
        // a millisecond value would be three orders of magnitude larger than the
        // elapsed time in seconds could ever be on a test device.
        assertTrue("uptime must be positive", sample.uptimeSeconds > 0)
        assertTrue(
            "uptime must be seconds, not milliseconds (got ${sample.uptimeSeconds})",
            sample.uptimeSeconds < 10_000_000,
        )
    }

    @Test
    fun thePlatformSourceReportsAPlausibleBatteryTemperature() {
        val sample = DeviceTelemetrySource(context).sample()

        // 0.0 is the documented "the platform will not say" value; when it does say,
        // it must be a plausible battery temperature, not a raw tenths-of-a-degree
        // reading (which would be ~300) or a nonsense value.
        assertTrue(
            "thermalTemp must be 0 or a plausible Celsius reading, got ${sample.thermalTemp}",
            sample.thermalTemp == 0.0 || (sample.thermalTemp in -20.0..120.0),
        )
    }

    @Test
    fun theRealReadingBecomesAWireCorrectFrame() {
        val frames = mutableListOf<String>()
        val reporter =
            TelemetryReporter(
                source = DeviceTelemetrySource(context),
                send = { frame ->
                    frames += frame

                    true
                },
                deviceId = "instrumented-device",
            )

        reporter.reportOnce()

        val frame = parse(frames.single())
        assertEquals("telemetry", frame.string("type"))
        assertEquals("instrumented-device", frame.string("deviceId"))
        assertTrue("uptime must be on the wire", frame.number("uptime") > 0)
    }

    @Test
    fun thePlatformSourceReportsCpuAndMemory() {
        val sample = DeviceTelemetrySource(context).sample()

        assertTrue("cpuCores must be positive", sample.cpuCores > 0)
        assertTrue(
            "cpuPercent must be 0-100, got ${sample.cpuPercent}",
            sample.cpuPercent in 0.0..100.0,
        )
        assertTrue("memoryTotalBytes must be positive", sample.memoryTotalBytes > 0)
        assertTrue(
            "memoryPercent must be 0-100, got ${sample.memoryPercent}",
            sample.memoryPercent in 0.0..100.0,
        )
        assertTrue(
            "appHeapPercent must be 0-100, got ${sample.appHeapPercent}",
            sample.appHeapPercent in 0.0..100.0,
        )
    }

    @Test
    fun thePlatformSourceReportsBatteryAndNetwork() {
        val sample = DeviceTelemetrySource(context).sample()

        assertTrue(
            "batteryLevel must be 0-100, got ${sample.batteryLevel}",
            sample.batteryLevel in 0..100,
        )
        assertTrue(
            "batteryTemperatureC must be plausible, got ${sample.batteryTemperatureC}",
            sample.batteryTemperatureC == 0.0 || sample.batteryTemperatureC in -20.0..120.0,
        )
        // The emulator has a network; a real device may report none. When it is
        // connected the transport must be named, and utilisation stays bounded.
        if (sample.networkConnected) {
            assertTrue("networkTransports must be named", sample.networkTransports.isNotEmpty())
        }
        assertTrue(
            "networkUtilizationPercent must be 0-100, got ${sample.networkUtilizationPercent}",
            sample.networkUtilizationPercent in 0.0..100.0,
        )
    }

    @Test
    fun theWireFrameCarriesTheV2Metrics() {
        val frames = mutableListOf<String>()
        TelemetryReporter(
            source = DeviceTelemetrySource(context),
            send = { frame ->
                frames += frame

                true
            },
            deviceId = "instrumented-device",
        ).reportOnce()

        val frame = parse(frames.single())
        assertTrue("cpuPercent must be on the wire", frame.number("cpuPercent") >= 0.0)
        assertTrue("memoryPercent must be on the wire", frame.number("memoryPercent") >= 0.0)
        assertTrue("batteryLevel must be on the wire", frame.number("batteryLevel") >= 0.0)
        // GPU is expected to be unavailable on the emulator; the flag must be
        // present and false, never a fabricated percentage.
        assertEquals("false", (frame["gpuAvailable"] as JsonPrimitive).content)
    }

    @Test
    fun theCollectorReportsTheV21Metrics() {
        val collector =
            DeviceMetricsCollector(context, TelemetryPolicy(true, true, true, true, true))
        // First pass primes the per-core jiffy deltas; the second has a baseline.
        collector.collect()
        val m = collector.collect()

        assertTrue("storageDataTotalBytes must be positive", m.storage.dataTotalBytes > 0)
        assertTrue("displayWidthPx must be positive", m.display.widthPx > 0)
        assertTrue("displayDensityDpi must be positive", m.display.densityDpi > 0)
        assertTrue("threadCount must be positive", m.appHealth.threadCount > 0)
        assertTrue("pssBytes must be positive", m.appHealth.pssBytes > 0)
        // /proc/stat is denied to app UIDs on modern Android (API 30+), so the
        // per-core list is either empty (blocked) or exactly one value per core.
        // It must never be a partial or fabricated list.
        assertTrue(
            "cpuCorePercent must be empty or one per core, got ${m.cpuDetail.corePercent.size} for ${m.cpuCores} cores",
            m.cpuDetail.corePercent.isEmpty() || m.cpuDetail.corePercent.size == m.cpuCores,
        )
        if (!m.cpuAvailable) {
            assertTrue(
                "blocked /proc/stat must not fabricate per-core readings",
                m.cpuDetail.corePercent.isEmpty(),
            )
        }
        if (!m.containerNetworkAvailable) {
            assertTrue(
                "blocked /proc/net/dev must not fabricate interfaces",
                m.networkDetail.interfaces.isEmpty(),
            )
        }
        assertTrue("thermalStatus must be 0..6, got ${m.thermal.status}", m.thermal.status in 0..6)
        assertTrue("emulator flag must be true on the AVD", m.posture.emulator)
        // installed-app inventory needs no usage grant, only the policy opt-in.
        assertTrue(
            "installedAppsAvailable must be true with the policy on",
            m.privacy.installedAppsAvailable,
        )
        assertTrue("installedAppCount must be positive", m.privacy.installedAppCount > 0)
        assertTrue("installedApps must not be empty", m.privacy.installedApps.isNotEmpty())
    }
}
