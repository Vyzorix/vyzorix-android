package com.vyzorix.connector.telemetry

import com.vyzorix.connector.cloud.AppStorageEntry
import com.vyzorix.connector.cloud.NetworkInterfaceEntry
import com.vyzorix.connector.cloud.ThermalZoneEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The telemetry frame the device puts on the wire.
 *
 * The server routes by the top-level `type` and reads the fields by their exact
 * camelCase names, so a frame that carries neither is stored as nothing. These
 * tests pin the shape and, in particular, the unit of `uptime`: seconds, matching
 * the server's `TelemetryFrame.uptime`, not milliseconds.
 */
class TelemetryReporterTest {
    private val source =
        TelemetryReporter.TelemetrySource {
            TelemetryReporter.Sample(
                uptimeSeconds = 4_200,
                riskScore = 0,
                audioMode = 0,
                bufferLevel = 0,
                thermalTemp = 31.5,
                speakerOn = false,
            )
        }

    private class CapturingSend {
        val frames = mutableListOf<String>()

        fun send(frame: String): Boolean {
            frames.add(frame)

            return true
        }
    }

    private fun reporter(
        send: (String) -> Boolean,
        clock: () -> Long = { 1_767_225_600_000 },
    ) = TelemetryReporter(
        source = source,
        send = send,
        deviceId = "dev-1",
        clock = clock,
    )

    private fun parse(frame: String): JsonObject = Json.parseToJsonElement(frame) as JsonObject

    private fun JsonObject.string(name: String): String = (get(name) as JsonPrimitive).content

    private fun JsonObject.number(name: String): Double =
        (get(name) as JsonPrimitive).content.toDouble()

    @Test
    fun `the frame carries the type the server routes on`() {
        val out = CapturingSend()
        reporter(out::send).reportOnce()

        val frame = parse(out.frames.single())
        assertEquals("telemetry", frame.string("type"))
    }

    @Test
    fun `the frame carries the server's field names`() {
        val out = CapturingSend()
        reporter(out::send).reportOnce()

        val frame = parse(out.frames.single())
        assertEquals("dev-1", frame.string("deviceId"))
        assertEquals(1_767_225_600_000.0, frame.number("timestamp"), 0.0)
        assertEquals(31.5, frame.number("thermalTemp"), 0.0)
    }

    @Test
    fun `uptime is reported in seconds, not milliseconds`() {
        val out = CapturingSend()
        reporter(out::send).reportOnce()

        val frame = parse(out.frames.single())
        // 4_200 s, not 4_200_000 ms: the server's column is seconds, and a
        // millisecond reading would report a device up for decades.
        assertEquals(4_200.0, frame.number("uptime"), 0.0)
    }

    @Test
    fun `reportOnce reports whether the socket took the frame`() {
        assertTrue(reporter({ true }).reportOnce())
        assertFalse(reporter({ false }).reportOnce())
    }

    @Test
    fun `the frame carries the config version and per-app digests`() {
        // These are what the server compares against the config it expects, so a frame
        // that drops them silently makes every device read as unknown drift.
        val out = CapturingSend()
        val source =
            TelemetryReporter.TelemetrySource {
                TelemetryReporter.Sample(
                    uptimeSeconds = 10,
                    configVersion = 7,
                    appDigests = mapOf("vfd" to "47584980637a11e1"),
                )
            }
        TelemetryReporter(
            source = source,
            send = out::send,
            deviceId = "dev-1",
        ).reportOnce()

        val frame = parse(out.frames.single())
        assertEquals(7.0, frame.number("configVersion"), 0.0)
        val digests = frame["appDigests"] as JsonObject
        assertEquals("47584980637a11e1", (digests["vfd"] as JsonPrimitive).content)
    }

    @Test
    fun `a device with no installed state reports version zero and no digests`() {
        // Zero is a real state ("holds no config"), distinct from the field being
        // absent, which the server reads as "does not report". The field must be
        // present so the two are distinguishable on the wire.
        val out = CapturingSend()
        reporter(out::send).reportOnce()

        val frame = parse(out.frames.single())
        assertEquals(0.0, frame.number("configVersion"), 0.0)
        assertTrue(frame["appDigests"] is JsonObject)
    }

    @Test
    fun `the frame carries the v2 device metrics`() {
        val out = CapturingSend()
        val source =
            TelemetryReporter.TelemetrySource {
                TelemetryReporter.Sample(
                    uptimeSeconds = 10,
                    cpuPercent = 42.5,
                    memoryPercent = 61.0,
                    appHeapPercent = 25.0,
                    batteryLevel = 88,
                    batteryTemperatureC = 33.5,
                    networkRxBps = 1_024,
                    networkTxBps = 512,
                    networkUtilizationPercent = 12.5,
                    containerRxBps = 2_048,
                    containerTxBps = 1_024,
                    gpuAvailable = false,
                )
            }
        TelemetryReporter(
            source = source,
            send = out::send,
            deviceId = "dev-1",
        ).reportOnce()

        val frame = parse(out.frames.single())
        assertEquals(42.5, frame.number("cpuPercent"), 0.0)
        assertEquals(61.0, frame.number("memoryPercent"), 0.0)
        assertEquals(25.0, frame.number("appHeapPercent"), 0.0)
        assertEquals(88.0, frame.number("batteryLevel"), 0.0)
        assertEquals(33.5, frame.number("batteryTemperatureC"), 0.0)
        assertEquals(1_024.0, frame.number("networkRxBps"), 0.0)
        assertEquals(512.0, frame.number("networkTxBps"), 0.0)
        assertEquals(12.5, frame.number("networkUtilizationPercent"), 0.0)
        assertEquals(2_048.0, frame.number("containerRxBps"), 0.0)
        assertEquals(1_024.0, frame.number("containerTxBps"), 0.0)
        assertFalse((frame["gpuAvailable"] as JsonPrimitive).content.toBoolean())
    }

    @Test
    fun `the frame carries the v2_1 device metrics`() {
        val out = CapturingSend()
        val source =
            TelemetryReporter.TelemetrySource {
                TelemetryReporter.Sample(
                    thermalStatus = 3,
                    thermalHeadroom = 1.2,
                    thermalZonesAvailable = true,
                    thermalZones = listOf(ThermalZoneEntry(name = "cpu", tempC = 55.0)),
                    cpuCorePercent = listOf(10.0, 20.0),
                    cpuFreqAvailable = true,
                    cpuFreqKHz = listOf(1_800_000, 2_400_000),
                    storageDataFreeBytes = 1_000,
                    storageDataTotalBytes = 10_000,
                    powerSaveMode = true,
                    interactive = true,
                    displayWidthPx = 1080,
                    displayRefreshRateHz = 60.0,
                    lowRamDevice = false,
                    emulator = true,
                    batteryPlugged = "usb",
                    batteryTechnology = "Li-ion",
                    memoryCachedBytes = 4_096,
                    gcCount = 7,
                    gcTimeMs = 21,
                    pssBytes = 1_024,
                    threadCount = 12,
                    processReadBytes = 100,
                    processWriteBytes = 200,
                    networkMetered = false,
                    wifiRssiDbm = -55,
                    wifiFrequencyMhz = 5180,
                    networkInterfaces =
                        listOf(
                            NetworkInterfaceEntry(name = "wlan0", rxBytes = 5, txBytes = 6),
                        ),
                    appStorageAvailable = true,
                    appStorage =
                        listOf(
                            AppStorageEntry(
                                packageName = "com.example",
                                dataBytes = 7,
                                cacheBytes = 8,
                                codeBytes = 9,
                            ),
                        ),
                    installedAppsAvailable = true,
                    installedAppCount = 3,
                    installedApps = listOf("a", "b", "c"),
                    cpuAvailable = true,
                    loadAvailable = true,
                    containerNetworkAvailable = true,
                    selinuxAvailable = true,
                    wifiIdentityAvailable = true,
                    wifiSsid = "lab",
                    wifiBssid = "aa:bb",
                    ipAddresses = "10.0.0.2",
                    dnsServers = "10.0.0.1",
                )
            }
        TelemetryReporter(source = source, send = out::send, deviceId = "dev-1").reportOnce()

        val frame = parse(out.frames.single())
        assertEquals(3.0, frame.number("thermalStatus"), 0.0)
        assertEquals(1.2, frame.number("thermalHeadroom"), 0.0)
        assertEquals(2, (frame["cpuCorePercent"] as JsonArray).size)
        assertEquals(2, (frame["cpuFreqKHz"] as JsonArray).size)
        assertEquals(1_000.0, frame.number("storageDataFreeBytes"), 0.0)
        assertEquals(1080.0, frame.number("displayWidthPx"), 0.0)
        assertEquals(-55.0, frame.number("wifiRssiDbm"), 0.0)
        assertEquals(1, (frame["networkInterfaces"] as JsonArray).size)
        assertEquals(1, (frame["appStorage"] as JsonArray).size)
        assertEquals(3, (frame["installedApps"] as JsonArray).size)
        assertEquals("lab", (frame["wifiSsid"] as JsonPrimitive).content)
        assertEquals("usb", (frame["batteryPlugged"] as JsonPrimitive).content)
        assertTrue(
            "cpuAvailable must be on the wire",
            (frame["cpuAvailable"] as JsonPrimitive).content.toBoolean(),
        )
    }

    /**
     * A non-finite reading is reported as zero rather than failing to encode.
     *
     * `PowerManager.getThermalHeadroom` answers NaN when the platform has no headroom
     * model for the device, and kotlinx.serialization refuses special floating-point
     * values — which threw on the telemetry thread and killed the process every interval.
     * 0.2.20 shipped this fix in the APK; it is ported here so the source matches it.
     */
    @Test
    fun `a non-finite reading is reported as zero`() {
        val out = CapturingSend()
        val nanSource =
            TelemetryReporter.TelemetrySource {
                TelemetryReporter.Sample(
                    uptimeSeconds = 1,
                    thermalHeadroom = Double.NaN,
                    cpuCorePercent = listOf(Double.NaN, 12.5),
                    thermalZones = listOf(ThermalZoneEntry(name = "cpu", tempC = Double.NaN)),
                )
            }

        val sent =
            TelemetryReporter(source = nanSource, send = out::send, deviceId = "dev-1")
                .reportOnce()

        assertTrue(sent)
        val frame = parse(out.frames.single())
        assertEquals(0.0, frame.number("thermalHeadroom"), 0.0)
        assertEquals(
            listOf(0.0, 12.5),
            (frame["cpuCorePercent"] as JsonArray).map { (it as JsonPrimitive).double },
        )
        val zone = (frame["thermalZones"] as JsonArray)[0] as JsonObject
        assertEquals(0.0, (zone["tempC"] as JsonPrimitive).double, 0.0)
    }
}
