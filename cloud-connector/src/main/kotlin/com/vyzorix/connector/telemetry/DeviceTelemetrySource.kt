package com.vyzorix.connector.telemetry

import android.content.Context
import android.os.SystemClock
import com.vyzorix.connector.cloud.AppStorageEntry
import com.vyzorix.connector.cloud.NetworkInterfaceEntry
import com.vyzorix.connector.cloud.ThermalZoneEntry
import com.vyzorix.connector.deploy.InstalledState
import com.vyzorix.connector.deploy.InstalledStateStore
import com.vyzorix.connector.deploy.InstalledStateTarget

/**
 * Reads the device's telemetry from the platform.
 *
 * Only facts the app can read without a privileged permission, and only ones that
 * mean something to the user: uptime and thermal state for device health.
 *
 * The `audioMode`, `bufferLevel` and `speakerOn` fields are reported as zeros
 * because **this device has no audio engine** — the design is a headless Debian
 * agent, not an audio router, and nothing in this repo produces those readings. The
 * server's telemetry schema carries the fields, so they are sent rather than omitted;
 * a dashboard that shows 0 can tell "no audio engine on this device" from "device not
 * reporting", whereas a fabricated number would hide which.
 *
 * Uptime is in **seconds**, not milliseconds: the server's `TelemetryFrame.uptime`
 * and its `uptime` column are seconds, so a millisecond reading would make every
 * device look as if it had been up for decades.
 *
 * Thermal state is the reading that matters most on hardware that throttles
 * throttles under sustained load), and `BatteryManager` reports it without a
 * permission. It is a battery temperature, not a CPU one — Android exposes no
 * unprivileged CPU sensor — so it is documented as such rather than presented as
 * something it is not.
 */
class DeviceTelemetrySource(
    private val context: Context,
    private val metrics: DeviceMetricsCollector = DeviceMetricsCollector(context),
    /**
     * Reads what the device is actually running, so the heartbeat can report it.
     *
     * Null disables the report (a build with no app storage): the frame then carries
     * zeros, which the server reads as "this device does not report state" rather
     * than as drift.
     */
    private val installedState: InstalledStateTarget? = null,
) : TelemetryReporter.TelemetrySource {
    // One field per wire field; see TelemetryReporter.reportOnce for the reason the
    // flat mapping is kept flat.
    @Suppress("LongMethod")
    override fun sample(): TelemetryReporter.Sample {
        // Read once per report, not per field: the file is written by another thread
        // (the apply thread) and a report must see one consistent state, not half of
        // one before a write and half after.
        val installed = installedState?.read() ?: InstalledState()
        val m = metrics.collect()

        return TelemetryReporter.Sample(
            uptimeSeconds = SystemClock.elapsedRealtime() / MILLIS_PER_SECOND,
            thermalTemp = m.batteryTemperatureC,
            riskScore = 0,
            audioMode = 0,
            bufferLevel = 0,
            speakerOn = false,
            cpuPercent = m.cpuPercent,
            cpuCores = m.cpuCores,
            load1 = m.load1,
            load5 = m.load5,
            load15 = m.load15,
            procRunning = m.procRunning,
            procTotal = m.procTotal,
            memoryUsedBytes = m.memoryUsedBytes,
            memoryTotalBytes = m.memoryTotalBytes,
            memoryAvailableBytes = m.memoryAvailableBytes,
            memoryPercent = m.memoryPercent,
            swapUsedBytes = m.swapUsedBytes,
            swapTotalBytes = m.swapTotalBytes,
            appHeapUsedBytes = m.appHeapUsedBytes,
            appHeapMaxBytes = m.appHeapMaxBytes,
            appHeapPercent = m.appHeapPercent,
            nativeHeapUsedBytes = m.nativeHeapUsedBytes,
            nativeHeapTotalBytes = m.nativeHeapTotalBytes,
            gpuPercent = m.gpuPercent,
            gpuAvailable = m.gpuAvailable,
            batteryLevel = m.batteryLevel,
            batteryCharging = m.batteryCharging,
            batteryTemperatureC = m.batteryTemperatureC,
            batteryVoltageMv = m.batteryVoltageMv,
            batteryHealth = m.batteryHealth,
            batteryCurrentUa = m.batteryCurrentUa,
            networkConnected = m.networkConnected,
            networkTransports = m.networkTransports,
            networkValidated = m.networkValidated,
            networkRxBytes = m.networkRxBytes,
            networkTxBytes = m.networkTxBytes,
            networkRxBps = m.networkRxBps,
            networkTxBps = m.networkTxBps,
            networkLinkDownKbps = m.networkLinkDownKbps,
            networkLinkUpKbps = m.networkLinkUpKbps,
            networkUtilizationPercent = m.networkUtilizationPercent,
            containerRxBytes = m.containerRxBytes,
            containerTxBytes = m.containerTxBytes,
            containerRxBps = m.containerRxBps,
            containerTxBps = m.containerTxBps,
            containerRxErrors = m.containerRxErrors,
            containerTxErrors = m.containerTxErrors,
            containerRxDropped = m.containerRxDropped,
            containerTxDropped = m.containerTxDropped,
            thermalStatus = m.thermal.status,
            thermalHeadroom = m.thermal.headroom,
            thermalZonesAvailable = m.thermal.zonesAvailable,
            thermalZones =
                m.thermal.zones.map {
                    ThermalZoneEntry(
                        name = it.name,
                        tempC = it.tempC,
                    )
                },
            cpuCorePercent = m.cpuDetail.corePercent,
            cpuFreqAvailable = m.cpuDetail.freqAvailable,
            cpuFreqKHz = m.cpuDetail.freqKHz,
            storageDataFreeBytes = m.storage.dataFreeBytes,
            storageDataTotalBytes = m.storage.dataTotalBytes,
            storageEmulatedFreeBytes = m.storage.emulatedFreeBytes,
            storageEmulatedTotalBytes = m.storage.emulatedTotalBytes,
            powerSaveMode = m.power.powerSaveMode,
            deviceIdleMode = m.power.deviceIdleMode,
            interactive = m.power.interactive,
            displayWidthPx = m.display.widthPx,
            displayHeightPx = m.display.heightPx,
            displayDensityDpi = m.display.densityDpi,
            displayRefreshRateHz = m.display.refreshRateHz,
            lowRamDevice = m.posture.lowRamDevice,
            deviceLocked = m.posture.deviceLocked,
            rootDetected = m.posture.rootDetected,
            selinuxEnforcing = m.posture.selinuxEnforcing,
            emulator = m.posture.emulator,
            batteryPlugged = m.batteryDetail.plugged,
            batteryTechnology = m.batteryDetail.technology,
            batteryChargeCounterUah = m.batteryDetail.chargeCounterUah,
            batteryEnergyCounterNwh = m.batteryDetail.energyCounterNwh,
            memoryCachedBytes = m.memoryDetail.cachedBytes,
            memoryBuffersBytes = m.memoryDetail.buffersBytes,
            memorySlabBytes = m.memoryDetail.slabBytes,
            memoryDirtyBytes = m.memoryDetail.dirtyBytes,
            memoryWritebackBytes = m.memoryDetail.writebackBytes,
            gcCount = m.appHealth.gcCount,
            gcTimeMs = m.appHealth.gcTimeMs,
            pssBytes = m.appHealth.pssBytes,
            rssBytes = m.appHealth.rssBytes,
            threadCount = m.appHealth.threadCount,
            processReadBytes = m.io.readBytes,
            processWriteBytes = m.io.writeBytes,
            networkMetered = m.networkDetail.metered,
            wifiRssiDbm = m.networkDetail.wifiRssiDbm,
            wifiFrequencyMhz = m.networkDetail.wifiFrequencyMhz,
            networkInterfaces =
                m.networkDetail.interfaces.map {
                    NetworkInterfaceEntry(
                        name = it.name,
                        rxBytes = it.rxBytes,
                        txBytes = it.txBytes,
                        rxErrors = it.rxErrors,
                        txErrors = it.txErrors,
                        rxDropped = it.rxDropped,
                        txDropped = it.txDropped,
                    )
                },
            appStorageAvailable = m.privacy.appStorageAvailable,
            appStorage =
                m.privacy.appStorage.map {
                    AppStorageEntry(
                        packageName = it.packageName,
                        dataBytes = it.dataBytes,
                        cacheBytes = it.cacheBytes,
                        codeBytes = it.codeBytes,
                    )
                },
            uidNetworkAvailable = m.privacy.uidNetworkAvailable,
            uidNetworkRxBytes = m.privacy.uidNetworkRxBytes,
            uidNetworkTxBytes = m.privacy.uidNetworkTxBytes,
            installedAppsAvailable = m.privacy.installedAppsAvailable,
            installedAppCount = m.privacy.installedAppCount,
            installedApps = m.privacy.installedApps,
            wifiIdentityAvailable = m.networkDetail.identityAvailable,
            wifiSsid = m.networkDetail.ssid,
            wifiBssid = m.networkDetail.bssid,
            ipAddresses = m.networkDetail.ipAddresses,
            dnsServers = m.networkDetail.dnsServers,
            cpuAvailable = m.cpuAvailable,
            loadAvailable = m.loadAvailable,
            containerNetworkAvailable = m.containerNetworkAvailable,
            selinuxAvailable = m.selinuxAvailable,
            latitude = m.location.latitude,
            longitude = m.location.longitude,
            locationAccuracyM = m.location.accuracyM,
            locationProvider = m.location.provider,
            locationCountry = m.location.country,
            locationArea = m.location.area,
            locationAt = m.location.at,
            locationAvailable = m.location.available,
            configVersion = installed.version,
            appDigests =
                installed.apps.mapValues { (_, artifacts) ->
                    InstalledStateStore.digest(artifacts).orEmpty()
                },
        )
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1000L

        /** Must match the applier's app-storage directory. */
        const val APPS_DIR = "apps"
    }
}
