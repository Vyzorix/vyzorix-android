package com.vyzorix.connector.telemetry

import android.util.Log
import com.vyzorix.connector.cloud.AppStorageEntry
import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.NetworkInterfaceEntry
import com.vyzorix.connector.cloud.TelemetryFrame
import com.vyzorix.connector.cloud.ThermalZoneEntry
import com.vyzorix.connector.cloud.sanitized
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.encodeToString

/**
 * Reports device telemetry on the cadence the config asks for.
 *
 * Telemetry is the device telling the server how it is: uptime, audio mode, buffer
 * level, thermal state. The server stores it and drives its threshold alerts from
 * it, so a device that never reports is invisible to the user — the dashboard
 * shows a device that is online with no telemetry at all, which reads as broken
 * rather than as "not reporting".
 *
 * The interval comes from the config (`vvv hb 60s`), not a constant, so the server
 * can slow reporting across devices without shipping a new APK. [updateInterval]
 * takes effect on the next tick.
 *
 * The readings come from a [TelemetrySource] rather than being collected here, so
 * the cadence and the frame are testable without a device.
 */
class TelemetryReporter(
    private val source: TelemetrySource,
    private val send: (String) -> Boolean,
    private val deviceId: String,
    /** The running app version, reported so the server's record stays current. */
    private val appVersion: String = "",
    private val clock: () -> Long = System::currentTimeMillis,
    initialIntervalSeconds: Int = DEFAULT_INTERVAL_SECONDS,
) {
    /** Supplies the device's current facts. Called once per report, on the timer thread. */
    fun interface TelemetrySource {
        fun sample(): Sample
    }

    /**
     * One telemetry reading. Mirrors the server's `TelemetryFrame`; every field but
     * uptime is optional there, so a device reports what it has.
     */
    data class Sample(
        val uptimeSeconds: Long = 0,
        val riskScore: Int = 0,
        val audioMode: Int = 0,
        val bufferLevel: Int = 0,
        val thermalTemp: Double = 0.0,
        val speakerOn: Boolean = false,
        val cpuPercent: Double = 0.0,
        val cpuCores: Int = 0,
        val load1: Double = 0.0,
        val load5: Double = 0.0,
        val load15: Double = 0.0,
        val procRunning: Int = 0,
        val procTotal: Int = 0,
        val memoryUsedBytes: Long = 0,
        val memoryTotalBytes: Long = 0,
        val memoryAvailableBytes: Long = 0,
        val memoryPercent: Double = 0.0,
        val swapUsedBytes: Long = 0,
        val swapTotalBytes: Long = 0,
        val appHeapUsedBytes: Long = 0,
        val appHeapMaxBytes: Long = 0,
        val appHeapPercent: Double = 0.0,
        val nativeHeapUsedBytes: Long = 0,
        val nativeHeapTotalBytes: Long = 0,
        val gpuPercent: Double = 0.0,
        val gpuAvailable: Boolean = false,
        val batteryLevel: Int = 0,
        val batteryCharging: Boolean = false,
        val batteryTemperatureC: Double = 0.0,
        val batteryVoltageMv: Int = 0,
        val batteryHealth: String = "",
        val batteryCurrentUa: Int = 0,
        val networkConnected: Boolean = false,
        val networkTransports: String = "",
        val networkValidated: Boolean = false,
        val networkRxBytes: Long = 0,
        val networkTxBytes: Long = 0,
        val networkRxBps: Long = 0,
        val networkTxBps: Long = 0,
        val networkLinkDownKbps: Int = 0,
        val networkLinkUpKbps: Int = 0,
        val networkUtilizationPercent: Double = 0.0,
        val containerRxBytes: Long = 0,
        val containerTxBytes: Long = 0,
        val containerRxBps: Long = 0,
        val containerTxBps: Long = 0,
        val containerRxErrors: Long = 0,
        val containerTxErrors: Long = 0,
        val containerRxDropped: Long = 0,
        val containerTxDropped: Long = 0,
        // --- Device metrics v2.1 ---
        val thermalStatus: Int = 0,
        val thermalHeadroom: Double = 0.0,
        val thermalZonesAvailable: Boolean = false,
        val thermalZones: List<ThermalZoneEntry> = emptyList(),
        val cpuCorePercent: List<Double> = emptyList(),
        val cpuFreqAvailable: Boolean = false,
        val cpuFreqKHz: List<Long> = emptyList(),
        val storageDataFreeBytes: Long = 0,
        val storageDataTotalBytes: Long = 0,
        val storageEmulatedFreeBytes: Long = 0,
        val storageEmulatedTotalBytes: Long = 0,
        val powerSaveMode: Boolean = false,
        val deviceIdleMode: Boolean = false,
        val interactive: Boolean = false,
        val displayWidthPx: Int = 0,
        val displayHeightPx: Int = 0,
        val displayDensityDpi: Int = 0,
        val displayRefreshRateHz: Double = 0.0,
        val lowRamDevice: Boolean = false,
        val deviceLocked: Boolean = false,
        val rootDetected: Boolean = false,
        val selinuxEnforcing: Boolean = false,
        val emulator: Boolean = false,
        val batteryPlugged: String = "",
        val batteryTechnology: String = "",
        val batteryChargeCounterUah: Int = 0,
        val batteryEnergyCounterNwh: Int = 0,
        val memoryCachedBytes: Long = 0,
        val memoryBuffersBytes: Long = 0,
        val memorySlabBytes: Long = 0,
        val memoryDirtyBytes: Long = 0,
        val memoryWritebackBytes: Long = 0,
        val gcCount: Long = 0,
        val gcTimeMs: Long = 0,
        val pssBytes: Long = 0,
        val rssBytes: Long = 0,
        val threadCount: Int = 0,
        val processReadBytes: Long = 0,
        val processWriteBytes: Long = 0,
        val networkMetered: Boolean = false,
        val wifiRssiDbm: Int = 0,
        val wifiFrequencyMhz: Int = 0,
        val networkInterfaces: List<NetworkInterfaceEntry> = emptyList(),
        val appStorageAvailable: Boolean = false,
        val appStorage: List<AppStorageEntry> = emptyList(),
        val uidNetworkAvailable: Boolean = false,
        val uidNetworkRxBytes: Long = 0,
        val uidNetworkTxBytes: Long = 0,
        val installedAppsAvailable: Boolean = false,
        val installedAppCount: Int = 0,
        val installedApps: List<String> = emptyList(),
        val wifiIdentityAvailable: Boolean = false,
        val wifiSsid: String = "",
        val wifiBssid: String = "",
        val ipAddresses: String = "",
        val dnsServers: String = "",
        val cpuAvailable: Boolean = false,
        val loadAvailable: Boolean = false,
        val containerNetworkAvailable: Boolean = false,
        val selinuxAvailable: Boolean = false,
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val locationAccuracyM: Double = 0.0,
        val locationProvider: String = "",
        val locationCountry: String = "",
        val locationArea: String = "",
        val locationAt: Long = 0,
        val locationAvailable: Boolean = false,
        /** The config version the device holds, 0 when none. */
        val configVersion: Int = 0,
        /** App name → the digest of the artifacts installed for it. */
        val appDigests: Map<String, String> = emptyMap(),
    )

    private val running = AtomicBoolean(false)

    @Volatile
    private var intervalSeconds: Int = initialIntervalSeconds.coerceAtLeast(MIN_INTERVAL_SECONDS)

    private var thread: Thread? = null

    /**
     * Applies a new cadence. A value below [MIN_INTERVAL_SECONDS] is clamped: the
     * server owns the value, but a typo in a config must not turn every device into a
     * request flood.
     */
    fun updateInterval(seconds: Int) {
        intervalSeconds = seconds.coerceAtLeast(MIN_INTERVAL_SECONDS)
    }

    /** Starts reporting. Idempotent. */
    fun start() {
        if (!running.compareAndSet(false, true)) return

        thread =
            Thread({ loop() }, "vyzorix-telemetry").apply {
                isDaemon = true
                start()
            }
    }

    /** Stops reporting. */
    fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
    }

    /**
     * Sends one report now and returns whether the socket took it.
     *
     * Exposed so a caller can report immediately on connect rather than waiting a
     * full interval: a device that just came online should not be invisible for the
     * first minute.
     *
     * The mapping below is one field per wire field. The frame and the sample share
     * their shape, so the copy is long by construction; folding it into helpers
     * would hide a dropped field, which is the one mistake this code can make.
     */
    @Suppress("LongMethod")
    fun reportOnce(): Boolean {
        val sample = source.sample()
        val frame =
            TelemetryFrame(
                timestamp = clock(),
                deviceId = deviceId,
                uptime = sample.uptimeSeconds,
                riskScore = sample.riskScore,
                audioMode = sample.audioMode,
                bufferLevel = sample.bufferLevel,
                thermalTemp = sample.thermalTemp,
                speakerOn = sample.speakerOn,
                cpuPercent = sample.cpuPercent,
                cpuCores = sample.cpuCores,
                load1 = sample.load1,
                load5 = sample.load5,
                load15 = sample.load15,
                procRunning = sample.procRunning,
                procTotal = sample.procTotal,
                memoryUsedBytes = sample.memoryUsedBytes,
                memoryTotalBytes = sample.memoryTotalBytes,
                memoryAvailableBytes = sample.memoryAvailableBytes,
                memoryPercent = sample.memoryPercent,
                swapUsedBytes = sample.swapUsedBytes,
                swapTotalBytes = sample.swapTotalBytes,
                appHeapUsedBytes = sample.appHeapUsedBytes,
                appHeapMaxBytes = sample.appHeapMaxBytes,
                appHeapPercent = sample.appHeapPercent,
                nativeHeapUsedBytes = sample.nativeHeapUsedBytes,
                nativeHeapTotalBytes = sample.nativeHeapTotalBytes,
                gpuPercent = sample.gpuPercent,
                gpuAvailable = sample.gpuAvailable,
                batteryLevel = sample.batteryLevel,
                batteryCharging = sample.batteryCharging,
                batteryTemperatureC = sample.batteryTemperatureC,
                batteryVoltageMv = sample.batteryVoltageMv,
                batteryHealth = sample.batteryHealth,
                batteryCurrentUa = sample.batteryCurrentUa,
                networkConnected = sample.networkConnected,
                networkTransports = sample.networkTransports,
                networkValidated = sample.networkValidated,
                networkRxBytes = sample.networkRxBytes,
                networkTxBytes = sample.networkTxBytes,
                networkRxBps = sample.networkRxBps,
                networkTxBps = sample.networkTxBps,
                networkLinkDownKbps = sample.networkLinkDownKbps,
                networkLinkUpKbps = sample.networkLinkUpKbps,
                networkUtilizationPercent = sample.networkUtilizationPercent,
                containerRxBytes = sample.containerRxBytes,
                containerTxBytes = sample.containerTxBytes,
                containerRxBps = sample.containerRxBps,
                containerTxBps = sample.containerTxBps,
                containerRxErrors = sample.containerRxErrors,
                containerTxErrors = sample.containerTxErrors,
                containerRxDropped = sample.containerRxDropped,
                containerTxDropped = sample.containerTxDropped,
                thermalStatus = sample.thermalStatus,
                thermalHeadroom = sample.thermalHeadroom,
                thermalZonesAvailable = sample.thermalZonesAvailable,
                thermalZones = sample.thermalZones,
                cpuCorePercent = sample.cpuCorePercent,
                cpuFreqAvailable = sample.cpuFreqAvailable,
                cpuFreqKHz = sample.cpuFreqKHz,
                storageDataFreeBytes = sample.storageDataFreeBytes,
                storageDataTotalBytes = sample.storageDataTotalBytes,
                storageEmulatedFreeBytes = sample.storageEmulatedFreeBytes,
                storageEmulatedTotalBytes = sample.storageEmulatedTotalBytes,
                powerSaveMode = sample.powerSaveMode,
                deviceIdleMode = sample.deviceIdleMode,
                interactive = sample.interactive,
                displayWidthPx = sample.displayWidthPx,
                displayHeightPx = sample.displayHeightPx,
                displayDensityDpi = sample.displayDensityDpi,
                displayRefreshRateHz = sample.displayRefreshRateHz,
                lowRamDevice = sample.lowRamDevice,
                deviceLocked = sample.deviceLocked,
                rootDetected = sample.rootDetected,
                selinuxEnforcing = sample.selinuxEnforcing,
                emulator = sample.emulator,
                batteryPlugged = sample.batteryPlugged,
                batteryTechnology = sample.batteryTechnology,
                batteryChargeCounterUah = sample.batteryChargeCounterUah,
                batteryEnergyCounterNwh = sample.batteryEnergyCounterNwh,
                memoryCachedBytes = sample.memoryCachedBytes,
                memoryBuffersBytes = sample.memoryBuffersBytes,
                memorySlabBytes = sample.memorySlabBytes,
                memoryDirtyBytes = sample.memoryDirtyBytes,
                memoryWritebackBytes = sample.memoryWritebackBytes,
                gcCount = sample.gcCount,
                gcTimeMs = sample.gcTimeMs,
                pssBytes = sample.pssBytes,
                rssBytes = sample.rssBytes,
                threadCount = sample.threadCount,
                processReadBytes = sample.processReadBytes,
                processWriteBytes = sample.processWriteBytes,
                networkMetered = sample.networkMetered,
                wifiRssiDbm = sample.wifiRssiDbm,
                wifiFrequencyMhz = sample.wifiFrequencyMhz,
                networkInterfaces = sample.networkInterfaces,
                appStorageAvailable = sample.appStorageAvailable,
                appStorage = sample.appStorage,
                uidNetworkAvailable = sample.uidNetworkAvailable,
                uidNetworkRxBytes = sample.uidNetworkRxBytes,
                uidNetworkTxBytes = sample.uidNetworkTxBytes,
                installedAppsAvailable = sample.installedAppsAvailable,
                installedAppCount = sample.installedAppCount,
                installedApps = sample.installedApps,
                wifiIdentityAvailable = sample.wifiIdentityAvailable,
                wifiSsid = sample.wifiSsid,
                wifiBssid = sample.wifiBssid,
                ipAddresses = sample.ipAddresses,
                dnsServers = sample.dnsServers,
                cpuAvailable = sample.cpuAvailable,
                loadAvailable = sample.loadAvailable,
                containerNetworkAvailable = sample.containerNetworkAvailable,
                selinuxAvailable = sample.selinuxAvailable,
                latitude = sample.latitude,
                longitude = sample.longitude,
                locationAccuracyM = sample.locationAccuracyM,
                locationProvider = sample.locationProvider,
                locationCountry = sample.locationCountry,
                locationArea = sample.locationArea,
                locationAt = sample.locationAt,
                locationAvailable = sample.locationAvailable,
                appVersion = appVersion,
                configVersion = sample.configVersion,
                appDigests = sample.appDigests,
            )

        // Encoded with the outbound config so the `type` discriminator is always on
        // the wire: the server routes frames by it, and the shared inbound config
        // drops defaults.
        return send(CloudJson.outbound.encodeToString(frame.sanitized()))
    }

    private fun loop() {
        while (running.get()) {
            // Telemetry is best-effort. An exception here used to kill the thread and,
            // with it, the whole process: one metric the platform cannot compute
            // (NaN thermal headroom) turned into a crash loop that reconnected every
            // few seconds. A failed report is now just a missed report.
            try {
                reportOnce()
            } catch (t: Throwable) {
                Log.w(TAG, "telemetry report failed; will retry next interval", t)
            }

            // Sleep in small slices so a stop or an interval change is noticed
            // promptly rather than after a full (possibly long) interval.
            var slept = 0L
            while (running.get() && slept < intervalSeconds * MILLIS_PER_SECOND) {
                try {
                    Thread.sleep(SLEEP_SLICE_MS)
                } catch (e: InterruptedException) {
                    // A stop is a request to end, not a failure.
                    Thread.currentThread().interrupt()

                    return
                }
                slept += SLEEP_SLICE_MS
            }
        }
    }

    companion object {
        private const val TAG = "VyzorixTelemetry"

        /** Matches the server's default (`DefaultTelemetryIntervalSeconds`). */
        const val DEFAULT_INTERVAL_SECONDS = 60

        /** A floor on the cadence, so a bad config cannot turn into a flood. */
        const val MIN_INTERVAL_SECONDS = 5

        private const val MILLIS_PER_SECOND = 1000L
        private const val SLEEP_SLICE_MS = 250L
    }
}
