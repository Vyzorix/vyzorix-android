package com.vyzorix.connector.telemetry

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.location.Geocoder
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import android.os.Debug
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.util.DisplayMetrics
import android.view.Display
import java.io.File
import java.util.Locale

/** One thermal zone as the kernel exposes it, already converted to Celsius. */
data class ThermalZone(
    val name: String,
    val tempC: Double,
)

/** One network interface's counters from `/proc/net/dev`. */
data class NetworkInterfaceStats(
    val name: String,
    val rxBytes: Long,
    val txBytes: Long,
    val rxErrors: Long,
    val txErrors: Long,
    val rxDropped: Long,
    val txDropped: Long,
)

/** One app's storage footprint, from `StorageStatsManager`. */
data class AppStorageStats(
    val packageName: String,
    val dataBytes: Long,
    val cacheBytes: Long,
    val codeBytes: Long,
)

data class ThermalMetrics(
    val status: Int = 0,
    val headroom: Double = 0.0,
    val zones: List<ThermalZone> = emptyList(),
    val zonesAvailable: Boolean = false,
)

data class CpuDetailMetrics(
    val corePercent: List<Double> = emptyList(),
    val freqKHz: List<Long> = emptyList(),
    val freqAvailable: Boolean = false,
)

data class StorageMetrics(
    val dataFreeBytes: Long = 0,
    val dataTotalBytes: Long = 0,
    val emulatedFreeBytes: Long = 0,
    val emulatedTotalBytes: Long = 0,
)

data class PowerMetrics(
    val powerSaveMode: Boolean = false,
    val deviceIdleMode: Boolean = false,
    val interactive: Boolean = false,
)

data class DisplayMetricsInfo(
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val densityDpi: Int = 0,
    val refreshRateHz: Double = 0.0,
)

data class PostureMetrics(
    val lowRamDevice: Boolean = false,
    val deviceLocked: Boolean = false,
    val rootDetected: Boolean = false,
    val selinuxEnforcing: Boolean = false,
    val selinuxAvailable: Boolean = false,
    val emulator: Boolean = false,
)

data class BatteryDetailMetrics(
    val plugged: String = "",
    val technology: String = "",
    val chargeCounterUah: Int = 0,
    val energyCounterNwh: Int = 0,
)

data class MemoryDetailMetrics(
    val cachedBytes: Long = 0,
    val buffersBytes: Long = 0,
    val slabBytes: Long = 0,
    val dirtyBytes: Long = 0,
    val writebackBytes: Long = 0,
)

data class AppHealthMetrics(
    val gcCount: Long = 0,
    val gcTimeMs: Long = 0,
    val pssBytes: Long = 0,
    val rssBytes: Long = 0,
    val threadCount: Int = 0,
)

data class ProcessIoMetrics(
    val readBytes: Long = 0,
    val writeBytes: Long = 0,
)

data class NetworkDetailMetrics(
    val metered: Boolean = false,
    val wifiRssiDbm: Int = 0,
    val wifiFrequencyMhz: Int = 0,
    val interfaces: List<NetworkInterfaceStats> = emptyList(),
    val identityAvailable: Boolean = false,
    val ssid: String = "",
    val bssid: String = "",
    val ipAddresses: String = "",
    val dnsServers: String = "",
)

data class LocationMetrics(
    val available: Boolean = false,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val accuracyM: Double = 0.0,
    val provider: String = "",
    val country: String = "",
    val area: String = "",
    val at: Long = 0L,
)

data class PrivacyMetrics(
    val appStorageAvailable: Boolean = false,
    val appStorage: List<AppStorageStats> = emptyList(),
    val uidNetworkAvailable: Boolean = false,
    val uidNetworkRxBytes: Long = 0,
    val uidNetworkTxBytes: Long = 0,
    val installedAppsAvailable: Boolean = false,
    val installedAppCount: Int = 0,
    val installedApps: List<String> = emptyList(),
)

data class DeviceMetrics(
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
    val thermal: ThermalMetrics = ThermalMetrics(),
    val cpuDetail: CpuDetailMetrics = CpuDetailMetrics(),
    val storage: StorageMetrics = StorageMetrics(),
    val power: PowerMetrics = PowerMetrics(),
    val display: DisplayMetricsInfo = DisplayMetricsInfo(),
    val posture: PostureMetrics = PostureMetrics(),
    val batteryDetail: BatteryDetailMetrics = BatteryDetailMetrics(),
    val memoryDetail: MemoryDetailMetrics = MemoryDetailMetrics(),
    val appHealth: AppHealthMetrics = AppHealthMetrics(),
    val io: ProcessIoMetrics = ProcessIoMetrics(),
    val networkDetail: NetworkDetailMetrics = NetworkDetailMetrics(),
    val privacy: PrivacyMetrics = PrivacyMetrics(),
    val cpuAvailable: Boolean = false,
    val loadAvailable: Boolean = false,
    val containerNetworkAvailable: Boolean = false,
    val selinuxAvailable: Boolean = false,
    val location: LocationMetrics = LocationMetrics(),
)

/**
 * Best-effort device metrics for the telemetry heartbeat. Every reading is
 * optional: a missing `/proc` file or an unsupported platform API yields zero
 * (or an `*Available = false` flag) rather than a fabricated number.
 *
 * The privacy-sensitive readings are gated by [TelemetryPolicy]; everything else
 * is always collected.
 *
 * Deliberately one class: every member is a reader for one `/proc` file or one
 * platform service, and they share the delta state below (last CPU, last byte
 * counters). Splitting them would mean threading that state through a second
 * object for no gain — the size is a consequence of how many sources a device has.
 */
@Suppress("LargeClass", "TooManyFunctions")
class DeviceMetricsCollector(
    private val context: Context,
    private val policy: TelemetryPolicy = TelemetryPolicy.fromPreferences(context),
) {
    private val lock = Any()

    private var lastCpu: CpuTimes? = null
    private var lastCores: List<CpuTimes> = emptyList()
    private var lastAtMs: Long = 0
    private var lastRxBytes: Long = 0
    private var lastTxBytes: Long = 0
    private var lastContainerRx: Long = 0
    private var lastContainerTx: Long = 0

    private companion object {
        /** Log tag for the reason a location read produced no fix. */
        const val TAG_LOCATION = "VyzorixLocation"

        /** How long a one-shot location fix may take before the report moves on. */
        const val LOCATION_FIX_TIMEOUT_SECONDS = 4L

        /** Window the platform averages thermal headroom over. */
        const val THERMAL_HEADROOM_SECONDS = 10

        /** Per-app storage rows reported; the tail is noise at estate scale. */
        const val TOP_STORAGE_APPS = 20

        /** Installed package names reported per report. */
        const val INSTALLED_PACKAGE_LIMIT = 200
    }

    // A snapshot is one flat pass over ~20 sources building one DTO. Extracting the
    // reads would only move the locals into parameters (over the parameter limit)
    // and hide the one-to-one mapping between what is read and what is reported.
    @Suppress("LongMethod")
    fun collect(): DeviceMetrics {
        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            val statText = readText("/proc/stat")
            val cpu = statText?.let(::parseProcStat)
            val cores = statText?.let(::parseProcStatPerCore) ?: emptyList()
            val load = readLoad()
            val memory = readMemory()
            val heap = readHeap()
            val gpu = readGpu()
            val battery = readBattery()
            val netDevText = readText("/proc/net/dev")
            val netDev = netDevText?.let(::parseProcNetDev).orEmpty()
            val network = readNetwork(netDev)
            val container = readContainer(netDev)
            val thermal = readThermal()
            val cpuDetail = readCpuDetail(cores)
            val storage = readStorage()
            val power = readPower()
            val display = readDisplay()
            val posture = readPosture()
            val memoryDetail =
                MemoryDetailMetrics(
                    cachedBytes = memory.cachedBytes,
                    buffersBytes = memory.buffersBytes,
                    slabBytes = memory.slabBytes,
                    dirtyBytes = memory.dirtyBytes,
                    writebackBytes = memory.writebackBytes,
                )
            val batteryDetail =
                BatteryDetailMetrics(
                    plugged = battery.plugged,
                    technology = battery.technology,
                    chargeCounterUah = battery.chargeCounterUah,
                    energyCounterNwh = battery.energyCounterNwh,
                )
            val appHealth = readAppHealth()
            val io = readProcessIo()
            val privacy = readPrivacy()
            val location = readLocation()

            val elapsedSec = if (lastAtMs == 0L) 0.0 else (now - lastAtMs) / 1000.0
            val rxRate = rate(network.rxBytes, lastRxBytes, elapsedSec)
            val txRate = rate(network.txBytes, lastTxBytes, elapsedSec)
            val containerRxRate = rate(container.rxBytes, lastContainerRx, elapsedSec)
            val containerTxRate = rate(container.txBytes, lastContainerTx, elapsedSec)

            val cpuPct = cpuPercent(lastCpu, cpu)
            lastCpu = cpu
            lastCores = cores
            lastAtMs = now
            lastRxBytes = network.rxBytes
            lastTxBytes = network.txBytes
            lastContainerRx = container.rxBytes
            lastContainerTx = container.txBytes

            val linkKbps = maxOf(network.linkDownKbps, network.linkUpKbps)
            val usedKbps = maxOf(rxRate, txRate) * 8.0 / 1000.0
            val utilization =
                if (linkKbps <= 0) 0.0 else (usedKbps * 100.0 / linkKbps).coerceIn(0.0, 100.0)

            return DeviceMetrics(
                cpuPercent = cpuPct,
                cpuCores = Runtime.getRuntime().availableProcessors(),
                load1 = load.load1,
                load5 = load.load5,
                load15 = load.load15,
                procRunning = load.running,
                procTotal = load.total,
                memoryUsedBytes = memory.usedBytes,
                memoryTotalBytes = memory.totalBytes,
                memoryAvailableBytes = memory.availableBytes,
                memoryPercent = memory.percent,
                swapUsedBytes = memory.swapUsedBytes,
                swapTotalBytes = memory.swapTotalBytes,
                appHeapUsedBytes = heap.appUsed,
                appHeapMaxBytes = heap.appMax,
                appHeapPercent = heap.appPercent,
                nativeHeapUsedBytes = heap.nativeUsed,
                nativeHeapTotalBytes = heap.nativeTotal,
                gpuPercent = gpu.percent,
                gpuAvailable = gpu.available,
                batteryLevel = battery.level,
                batteryCharging = battery.charging,
                batteryTemperatureC = battery.temperatureC,
                batteryVoltageMv = battery.voltageMv,
                batteryHealth = battery.health,
                batteryCurrentUa = battery.currentUa,
                networkConnected = network.connected,
                networkTransports = network.transports,
                networkValidated = network.validated,
                networkRxBytes = network.rxBytes,
                networkTxBytes = network.txBytes,
                networkRxBps = rxRate.toLong(),
                networkTxBps = txRate.toLong(),
                networkLinkDownKbps = network.linkDownKbps,
                networkLinkUpKbps = network.linkUpKbps,
                networkUtilizationPercent = utilization,
                containerRxBytes = container.rxBytes,
                containerTxBytes = container.txBytes,
                containerRxBps = containerRxRate.toLong(),
                containerTxBps = containerTxRate.toLong(),
                containerRxErrors = container.rxErrors,
                containerTxErrors = container.txErrors,
                containerRxDropped = container.rxDropped,
                containerTxDropped = container.txDropped,
                thermal = thermal,
                cpuDetail = cpuDetail,
                storage = storage,
                power = power,
                display = display,
                posture = posture,
                batteryDetail = batteryDetail,
                memoryDetail = memoryDetail,
                appHealth = appHealth,
                io = io,
                networkDetail = networkDetail(network),
                privacy = privacy,
                cpuAvailable = cpu != null,
                loadAvailable = load.available,
                containerNetworkAvailable = netDevText != null,
                selinuxAvailable = posture.selinuxAvailable,
                location = location,
            )
        }
    }

    // --- CPU -----------------------------------------------------------------

    private fun readCpuDetail(cores: List<CpuTimes>): CpuDetailMetrics {
        val perCore =
            if (cores.isNotEmpty() && cores.size == lastCores.size) {
                cores.indices.map { i -> corePercent(lastCores[i], cores[i]) }
            } else {
                emptyList()
            }
        val freq = readCpuFreq()
        return CpuDetailMetrics(
            corePercent = perCore,
            freqKHz = freq,
            freqAvailable = freq.isNotEmpty(),
        )
    }

    private fun corePercent(
        previous: CpuTimes,
        current: CpuTimes,
    ): Double {
        val total = current.totalJiffies - previous.totalJiffies
        val idle = current.idleJiffies - previous.idleJiffies
        if (total <= 0) return 0.0
        return ((total - idle) * 100.0 / total).coerceIn(0.0, 100.0)
    }

    private fun readCpuFreq(): List<Long> {
        val cores = Runtime.getRuntime().availableProcessors()
        val out = ArrayList<Long>(cores)
        for (i in 0 until cores) {
            val value =
                readText("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                    ?.trim()
                    ?.toLongOrNull()
            if (value != null) out.add(value)
        }
        return out
    }

    private fun cpuPercent(
        previous: CpuTimes?,
        current: CpuTimes?,
    ): Double {
        if (previous == null || current == null) return 0.0
        val total = current.totalJiffies - previous.totalJiffies
        val idle = current.idleJiffies - previous.idleJiffies
        if (total <= 0) return 0.0
        return ((total - idle) * 100.0 / total).coerceIn(0.0, 100.0)
    }

    private data class Load(
        val load1: Double,
        val load5: Double,
        val load15: Double,
        val running: Int,
        val total: Int,
        val available: Boolean = false,
    )

    private fun readLoad(): Load {
        val text = readText("/proc/loadavg") ?: return Load(0.0, 0.0, 0.0, 0, 0)
        val parts = text.trim().split(Regex("\\s+"))
        val process = parts.getOrNull(3)?.split("/")
        return Load(
            load1 = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0,
            load5 = parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0,
            load15 = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0,
            running = process?.getOrNull(0)?.toIntOrNull() ?: 0,
            total = process?.getOrNull(1)?.toIntOrNull() ?: 0,
            available = true,
        )
    }

    // --- Memory --------------------------------------------------------------

    private data class Memory(
        val usedBytes: Long,
        val totalBytes: Long,
        val availableBytes: Long,
        val percent: Double,
        val swapUsedBytes: Long,
        val swapTotalBytes: Long,
        val cachedBytes: Long,
        val buffersBytes: Long,
        val slabBytes: Long,
        val dirtyBytes: Long,
        val writebackBytes: Long,
    )

    private fun readMemory(): Memory {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        val total = if (info.totalMem > 0) info.totalMem else 0L
        val available = if (info.availMem > 0) info.availMem else 0L
        val used = if (total > 0) (total - available).coerceAtLeast(0) else 0L
        val memInfo = readText("/proc/meminfo")?.let(::parseMemInfo)
        val swapTotal = (memInfo?.swapTotalKb ?: 0L) * 1024L
        val swapFree = (memInfo?.swapFreeKb ?: 0L) * 1024L
        return Memory(
            usedBytes = used,
            totalBytes = total,
            availableBytes = available,
            percent = if (total > 0) used * 100.0 / total else 0.0,
            swapUsedBytes = (swapTotal - swapFree).coerceAtLeast(0),
            swapTotalBytes = swapTotal,
            cachedBytes = (memInfo?.cachedKb ?: 0L) * 1024L,
            buffersBytes = (memInfo?.buffersKb ?: 0L) * 1024L,
            slabBytes = (memInfo?.slabKb ?: 0L) * 1024L,
            dirtyBytes = (memInfo?.dirtyKb ?: 0L) * 1024L,
            writebackBytes = (memInfo?.writebackKb ?: 0L) * 1024L,
        )
    }

    private data class Heap(
        val appUsed: Long,
        val appMax: Long,
        val appPercent: Double,
        val nativeUsed: Long,
        val nativeTotal: Long,
    )

    private fun readHeap(): Heap {
        val runtime = Runtime.getRuntime()
        val appUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0)
        val appMax = runtime.maxMemory()
        return Heap(
            appUsed = appUsed,
            appMax = appMax,
            appPercent = if (appMax > 0) appUsed * 100.0 / appMax else 0.0,
            nativeUsed = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0),
            nativeTotal = Debug.getNativeHeapSize().coerceAtLeast(0),
        )
    }

    // --- GPU -----------------------------------------------------------------

    private data class Gpu(
        val percent: Double,
        val available: Boolean,
    )

    private fun readGpu(): Gpu {
        // Qualcomm exposes busy/total pairs here; other vendors do not expose an
        // unprivileged GPU counter. A missing file means "unavailable", never 0%.
        val text = readText("/sys/class/kgsl/kgsl-3d0/gpubusy") ?: return Gpu(0.0, false)
        val parts = text.trim().split(Regex("\\s+"))
        val busy = parts.getOrNull(0)?.toDoubleOrNull() ?: return Gpu(0.0, false)
        val total = parts.getOrNull(1)?.toDoubleOrNull() ?: return Gpu(0.0, false)
        if (total <= 0) return Gpu(0.0, false)
        return Gpu((busy * 100.0 / total).coerceIn(0.0, 100.0), true)
    }

    // --- Battery -------------------------------------------------------------

    private data class Battery(
        val level: Int,
        val charging: Boolean,
        val temperatureC: Double,
        val voltageMv: Int,
        val health: String,
        val currentUa: Int,
        val plugged: String,
        val technology: String,
        val chargeCounterUah: Int,
        val energyCounterNwh: Int,
    )

    private fun readBattery(): Battery {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
        val statusCode = status?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging =
            statusCode == BatteryManager.BATTERY_STATUS_CHARGING ||
                statusCode == BatteryManager.BATTERY_STATUS_FULL
        val tenths = status?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val healthCode = status?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        return Battery(
            level = level,
            charging = charging,
            temperatureC = tenths / 10.0,
            voltageMv = status?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0,
            health = batteryHealth(healthCode),
            currentUa = propertyOrZero(manager, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            plugged = batteryPlugged(status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0),
            technology = status?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY).orEmpty(),
            chargeCounterUah =
                propertyOrZero(
                    manager,
                    BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER,
                ),
            energyCounterNwh =
                propertyOrZero(
                    manager,
                    BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER,
                ),
        )
    }

    /** `getIntProperty` returns `Integer.MIN_VALUE` for an unsupported property. */
    private fun propertyOrZero(
        manager: BatteryManager?,
        property: Int,
    ): Int {
        val value = manager?.getIntProperty(property) ?: return 0
        return if (value == Int.MIN_VALUE) 0 else value
    }

    private fun batteryPlugged(code: Int): String =
        when (code) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            8 -> "dock"
            else -> "none"
        }

    private fun batteryHealth(code: Int): String =
        when (code) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
            else -> "unknown"
        }

    // --- Thermal -------------------------------------------------------------

    private fun readThermal(): ThermalMetrics {
        val status =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (
                    context.getSystemService(
                        Context.POWER_SERVICE,
                    ) as? PowerManager
                )?.currentThermalStatus
                    ?: 0
            } else {
                0
            }
        val headroom =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    // getThermalHeadroom returns NaN on platforms that cannot
                    // compute it (the Nokia C22 is one). NaN is not JSON, so a
                    // non-finite reading is reported as zero instead.
                    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                        ?.getThermalHeadroom(THERMAL_HEADROOM_SECONDS)
                        ?.takeIf { it.isFinite() }
                        ?.toDouble() ?: 0.0
                } catch (_: Exception) {
                    0.0
                }
            } else {
                0.0
            }
        val zones = readThermalZones()
        return ThermalMetrics(
            status = status,
            headroom = headroom,
            zones = zones,
            zonesAvailable = zones.isNotEmpty(),
        )
    }

    private fun readThermalZones(): List<ThermalZone> {
        val dir = File("/sys/class/thermal")
        val entries =
            try {
                dir.listFiles { file -> file.name.startsWith("thermal_zone") }
            } catch (_: Exception) {
                null
            } ?: return emptyList()

        val zones = ArrayList<ThermalZone>()
        for (entry in entries.sortedBy { it.name }.take(16)) {
            val milli = readText("${entry.path}/temp")?.trim()?.toLongOrNull() ?: continue
            val name = readText("${entry.path}/type")?.trim().orEmpty().ifEmpty { entry.name }
            zones.add(ThermalZone(name = name, tempC = milli / 1000.0))
        }
        return zones
    }

    // --- Storage / power / display / posture ---------------------------------

    private fun readStorage(): StorageMetrics {
        val (dataFree, dataTotal) = statFs(Environment.getDataDirectory())
        val (emulatedFree, emulatedTotal) = statFs(Environment.getExternalStorageDirectory())
        return StorageMetrics(
            dataFreeBytes = dataFree,
            dataTotalBytes = dataTotal,
            emulatedFreeBytes = emulatedFree,
            emulatedTotalBytes = emulatedTotal,
        )
    }

    private fun statFs(dir: File?): Pair<Long, Long> {
        if (dir == null) return 0L to 0L
        return try {
            val stat = StatFs(dir.path)
            stat.availableBytes to stat.totalBytes
        } catch (_: Exception) {
            0L to 0L
        }
    }

    private fun readPower(): PowerMetrics {
        val manager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return PowerMetrics(
            powerSaveMode = manager?.isPowerSaveMode ?: false,
            deviceIdleMode = manager?.isDeviceIdleMode ?: false,
            interactive = manager?.isInteractive ?: false,
        )
    }

    private fun readDisplay(): DisplayMetricsInfo {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = manager?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        return DisplayMetricsInfo(
            widthPx = metrics.widthPixels,
            heightPx = metrics.heightPixels,
            densityDpi = metrics.densityDpi,
            refreshRateHz = display?.refreshRate?.toDouble() ?: 0.0,
        )
    }

    private fun readPosture(): PostureMetrics {
        val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val selinux = readText("/sys/fs/selinux/enforce")
        return PostureMetrics(
            lowRamDevice = activity?.isLowRamDevice ?: false,
            deviceLocked = keyguard?.isDeviceLocked ?: false,
            rootDetected = detectRoot(),
            selinuxEnforcing = selinux?.trim() == "1",
            selinuxAvailable = selinux != null,
            emulator = isEmulator(),
        )
    }

    private fun detectRoot(): Boolean {
        // An emulator ships a `su` for `adb root`, and `test-keys` is a build-signing
        // signal. Neither means an app can obtain root, so neither is root here: the
        // emulator is reported by `emulator`, and `su` presence on a real build is
        // still evidence of an app-usable root.
        if (isEmulator()) return false
        if (Build.TAGS?.contains("test-keys") == true) return false

        val paths =
            listOf(
                "/system/app/Superuser.apk",
                "/sbin/su",
                "/system/bin/su",
                "/system/xbin/su",
                "/data/local/xbin/su",
                "/data/local/bin/su",
                "/system/sd/xbin/su",
                "/system/bin/failsafe/su",
                "/data/local/su",
                "/su/bin/su",
            )
        return paths.any { path ->
            try {
                File(path).exists()
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun isEmulator(): Boolean {
        val fingerprint = Build.FINGERPRINT
        return fingerprint.startsWith("generic") ||
            fingerprint.startsWith("unknown") ||
            Build.MODEL.contains("google_sdk") ||
            Build.MODEL.contains("Emulator") ||
            Build.MODEL.contains("Android SDK built for") ||
            Build.HARDWARE.contains("goldfish") ||
            Build.HARDWARE.contains("ranchu") ||
            Build.PRODUCT.contains("sdk") ||
            Build.PRODUCT.contains("google_sdk") ||
            Build.BRAND.startsWith("generic") ||
            Build.DEVICE.startsWith("generic")
    }

    // --- App health / own-process I/O ----------------------------------------

    private fun readAppHealth(): AppHealthMetrics {
        val gcCount = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: 0L
        val gcTime = Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull() ?: 0L
        val pss = Debug.getPss().toLong().coerceAtLeast(0) * 1024L
        val status = readText("/proc/self/status")?.let(::parseProcSelfStatus)
        val rss = (status?.vmRssKb ?: 0L) * 1024L
        return AppHealthMetrics(
            gcCount = gcCount,
            gcTimeMs = gcTime,
            pssBytes = pss,
            rssBytes = rss,
            threadCount = status?.threads ?: Thread.activeCount(),
        )
    }

    private fun readProcessIo(): ProcessIoMetrics {
        val io = readText("/proc/self/io")?.let(::parseProcSelfIo) ?: return ProcessIoMetrics()
        return ProcessIoMetrics(readBytes = io.readBytes, writeBytes = io.writeBytes)
    }

    // --- Network -------------------------------------------------------------

    private data class Network(
        val connected: Boolean,
        val transports: String,
        val validated: Boolean,
        val rxBytes: Long,
        val txBytes: Long,
        val linkDownKbps: Int,
        val linkUpKbps: Int,
        val metered: Boolean,
        val wifiRssiDbm: Int,
        val wifiFrequencyMhz: Int,
        val interfaces: List<NetworkInterfaceStats>,
        val identity: NetworkIdentity,
    )

    /** The active network's transports, in the wire vocabulary (`wifi,cellular`). */
    private fun transportsOf(capabilities: NetworkCapabilities?): String {
        if (capabilities == null) return ""
        return buildList {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
        }.joinToString(",")
    }

    private fun readNetwork(netDev: Map<String, NetDevStats>): Network {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        // ACCESS_NETWORK_STATE is a normal permission, but a library consumer (or a
        // test APK) may not hold it. Treat a refusal as "not connected" rather than
        // crashing the heartbeat.
        val network =
            try {
                manager?.activeNetwork
            } catch (_: SecurityException) {
                null
            }
        val capabilities =
            try {
                network?.let { manager?.getNetworkCapabilities(it) }
            } catch (_: SecurityException) {
                null
            }
        val transports = transportsOf(capabilities)

        var linkDown = capabilities?.linkDownstreamBandwidthKbps ?: 0
        var linkUp = capabilities?.linkUpstreamBandwidthKbps ?: 0
        // connectionInfo returns the last network even after Wi-Fi is turned off, with
        // rssi -127 and the old SSID. Only report Wi-Fi values when Wi-Fi is the active
        // transport, or a cellular device reads as a weak Wi-Fi link.
        val wifiActive = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val wifi = if (wifiActive) readWifi() else Wifi(0, 0, 0, "", "")
        if (wifiActive && wifi.linkKbps > 0) {
            linkDown = maxOf(linkDown, wifi.linkKbps)
            linkUp = maxOf(linkUp, wifi.linkKbps)
        }

        val rx =
            TrafficStats.getTotalRxBytes().takeIf { it != TrafficStats.UNSUPPORTED.toLong() } ?: 0L
        val tx =
            TrafficStats.getTotalTxBytes().takeIf { it != TrafficStats.UNSUPPORTED.toLong() } ?: 0L

        val metered =
            try {
                manager?.isActiveNetworkMetered ?: false
            } catch (_: SecurityException) {
                false
            }

        val link =
            try {
                network?.let { manager?.getLinkProperties(it) }
            } catch (_: SecurityException) {
                null
            }
        val identity =
            if (policy.networkIdentity) {
                readNetworkIdentity(
                    link,
                    wifi,
                )
            } else {
                NetworkIdentity()
            }

        return Network(
            connected = capabilities != null,
            transports = transports,
            validated =
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            rxBytes = rx,
            txBytes = tx,
            linkDownKbps = linkDown,
            linkUpKbps = linkUp,
            metered = metered,
            wifiRssiDbm = wifi.rssi,
            wifiFrequencyMhz = wifi.frequency,
            interfaces =
                nonLoopbackInterfaces(netDev).map { (name, value) ->
                    NetworkInterfaceStats(
                        name = name,
                        rxBytes = value.rxBytes,
                        txBytes = value.txBytes,
                        rxErrors = value.rxErrors,
                        txErrors = value.txErrors,
                        rxDropped = value.rxDropped,
                        txDropped = value.txDropped,
                    )
                },
            identity = identity,
        )
    }

    private fun networkDetail(network: Network): NetworkDetailMetrics =
        NetworkDetailMetrics(
            metered = network.metered,
            wifiRssiDbm = network.wifiRssiDbm,
            wifiFrequencyMhz = network.wifiFrequencyMhz,
            interfaces = network.interfaces,
            identityAvailable = network.identity.available,
            ssid = network.identity.ssid,
            bssid = network.identity.bssid,
            ipAddresses = network.identity.ipAddresses,
            dnsServers = network.identity.dnsServers,
        )

    private data class Wifi(
        val linkKbps: Int,
        val rssi: Int,
        val frequency: Int,
        val ssid: String,
        val bssid: String,
    )

    @Suppress("DEPRECATION")
    private fun readWifi(): Wifi =
        try {
            val manager =
                context.applicationContext.getSystemService(
                    Context.WIFI_SERVICE,
                ) as? WifiManager
            val info = manager?.connectionInfo
            if (info == null) {
                Wifi(0, 0, 0, "", "")
            } else {
                val link =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        maxOf(info.rxLinkSpeedMbps, info.txLinkSpeedMbps) * 1000
                    } else {
                        info.linkSpeed * 1000
                    }
                Wifi(link, info.rssi, info.frequency, info.ssid.orEmpty(), info.bssid.orEmpty())
            }
        } catch (_: SecurityException) {
            // ACCESS_WIFI_STATE is not guaranteed for a library consumer. The link
            // speed and identity are optimisations; without them they stay 0/empty.
            Wifi(0, 0, 0, "", "")
        } catch (_: Exception) {
            Wifi(0, 0, 0, "", "")
        }

    private data class NetworkIdentity(
        val available: Boolean = false,
        val ssid: String = "",
        val bssid: String = "",
        val ipAddresses: String = "",
        val dnsServers: String = "",
    )

    private fun readNetworkIdentity(
        link: LinkProperties?,
        wifi: Wifi,
    ): NetworkIdentity {
        val addresses = link?.linkAddresses?.mapNotNull { it.address?.hostAddress }.orEmpty()
        val dns = link?.dnsServers?.mapNotNull { it?.hostAddress }.orEmpty()
        // An SSID of "<unknown ssid>" means the platform redacted it (no location
        // grant); report it as absent rather than sending a placeholder.
        val ssid = wifi.ssid.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }.orEmpty()
        val bssid = wifi.bssid.takeIf { it.isNotEmpty() && it != "02:00:00:00:00:00" }.orEmpty()
        val available =
            ssid.isNotEmpty() || bssid.isNotEmpty() || addresses.isNotEmpty() || dns.isNotEmpty()
        return NetworkIdentity(
            available = available,
            ssid = ssid,
            bssid = bssid,
            ipAddresses = addresses.joinToString(","),
            dnsServers = dns.joinToString(","),
        )
    }

    private data class Container(
        val rxBytes: Long,
        val txBytes: Long,
        val rxErrors: Long,
        val txErrors: Long,
        val rxDropped: Long,
        val txDropped: Long,
    )

    private fun readContainer(netDev: Map<String, NetDevStats>): Container {
        val aggregate = aggregateContainerNetwork(netDev)
        return Container(
            rxBytes = aggregate.rxBytes,
            txBytes = aggregate.txBytes,
            rxErrors = aggregate.rxErrors,
            txErrors = aggregate.txErrors,
            rxDropped = aggregate.rxDropped,
            txDropped = aggregate.txDropped,
        )
    }

    // --- Location ------------------------------------------------------------

    // The permission is checked immediately below and the call is wrapped in a
    // SecurityException catch; lint cannot follow the booleans into the loop.
    @SuppressLint("MissingPermission")
    private fun readLocation(): LocationMetrics {
        if (!policy.deviceLocation) return LocationMetrics()
        val fine =
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val coarse =
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            Log.i(TAG_LOCATION, "no fix: location permission not granted (fine=$fine coarse=$coarse)")

            return LocationMetrics()
        }

        val manager =
            context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return LocationMetrics()

        var best: android.location.Location? = null
        // Prefer network/passive fixes: indoors and on emulators they are the
        // practical source, and GPS alone is not a reliable "current" reading.
        for (provider in listOf(
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
            LocationManager.GPS_PROVIDER,
        )) {
            val location =
                try {
                    manager.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } catch (_: Exception) {
                    null
                }
            if (location != null && (best == null || location.time > best.time)) {
                best = location
            }
        }
        // No last-known fix is common on a phone whose location has only just been
        // enabled, or where no other app has asked for updates. Ask for one current
        // fix rather than reporting nothing.
        val location = best ?: currentFix(manager)
        if (location == null) {
            val providers =
                listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                    .joinToString(",") {
                        "$it=" + runCatching { manager.isProviderEnabled(it) }.getOrDefault(false)
                    }
            Log.i(TAG_LOCATION, "no fix: lastKnown=absent providers=$providers")

            return LocationMetrics()
        }
        val (country, area) = reverseGeocode(location.latitude, location.longitude)
        return LocationMetrics(
            available = true,
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyM = location.accuracy.toDouble(),
            provider = location.provider.orEmpty(),
            country = country,
            area = area,
            at = location.time,
        )
    }

    /**
     * One current fix, bounded by a timeout.
     *
     * [LocationManager.getLastKnownLocation] is empty until some app requests updates,
     * so a device that has just had location enabled reports nothing. A single request
     * fills that gap without subscribing to a stream.
     */
    @Suppress("DEPRECATION", "MissingPermission")
    private fun currentFix(manager: LocationManager): android.location.Location? {
        val providers =
            listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }

        // Try each enabled provider: a network provider with no fix (no Wi-Fi/cell
        // location, or a cold cache) must not stop GPS from being asked.
        for (provider in providers) {
            requestFix(manager, provider)?.let { return it }
        }

        return null
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun requestFix(
        manager: LocationManager,
        provider: String,
    ): android.location.Location? {
        val latch = java.util.concurrent.CountDownLatch(1)
        var fix: android.location.Location? = null

        val listener =
            object : android.location.LocationListener {
                override fun onLocationChanged(location: android.location.Location) {
                    fix = location
                    latch.countDown()
                }

                override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit

                override fun onProviderEnabled(provider: String) = Unit

                override fun onProviderDisabled(provider: String) = Unit
            }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.getCurrentLocation(provider, null, context.mainExecutor) { location ->
                    fix = location
                    latch.countDown()
                }
            } else {
                manager.requestSingleUpdate(provider, listener, android.os.Looper.getMainLooper())
            }
            latch.await(LOCATION_FIX_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
            // Permission revoked mid-read, provider gone, or interrupted: no fix.
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                runCatching { manager.removeUpdates(listener) }
            }
        }

        return fix
    }

    /** Best-effort reverse geocode; an unavailable service leaves both empty. */
    @Suppress("DEPRECATION")
    private fun reverseGeocode(
        latitude: Double,
        longitude: Double,
    ): Pair<String, String> {
        return try {
            if (!Geocoder.isPresent()) return "" to ""
            val geocoder = Geocoder(context, Locale.getDefault())
            val address =
                geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()
                    ?: return "" to ""
            val country = address.countryName.orEmpty()
            val area =
                address.locality
                    ?: address.subAdminArea
                    ?: address.adminArea
                    ?: ""
            country to area
        } catch (_: Exception) {
            "" to ""
        }
    }

    // --- Privacy-gated -------------------------------------------------------

    private fun readPrivacy(): PrivacyMetrics {
        val appStorage = if (policy.perAppStorage) readAppStorage() else emptyList()
        val uidNetwork = if (policy.perUidNetwork) readUidNetwork() else 0L to 0L
        val installed = if (policy.installedApps) readInstalledApps() else null
        return PrivacyMetrics(
            appStorageAvailable = appStorage.isNotEmpty(),
            appStorage = appStorage,
            uidNetworkAvailable = policy.perUidNetwork && uidNetwork != (0L to 0L),
            uidNetworkRxBytes = uidNetwork.first,
            uidNetworkTxBytes = uidNetwork.second,
            installedAppsAvailable = installed != null,
            installedAppCount = installed?.first ?: 0,
            installedApps = installed?.second.orEmpty(),
        )
    }

    private fun hasUsageAccess(): Boolean {
        val appOps =
            context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                )
            }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun readAppStorage(): List<AppStorageStats> {
        if (!hasUsageAccess()) return emptyList()
        val manager =
            context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
                ?: return emptyList()
        val packages =
            try {
                context.packageManager.getInstalledPackages(0)
            } catch (_: Exception) {
                return emptyList()
            }
        val user = Process.myUserHandle()
        val out = ArrayList<AppStorageStats>()
        for (pkg in packages.take(100)) {
            try {
                val stats =
                    manager.queryStatsForPackage(
                        StorageManager.UUID_DEFAULT,
                        pkg.packageName,
                        user,
                    )
                val total = stats.dataBytes + stats.cacheBytes + stats.appBytes
                if (total > 0) {
                    out.add(
                        AppStorageStats(
                            packageName = pkg.packageName,
                            dataBytes = stats.dataBytes,
                            cacheBytes = stats.cacheBytes,
                            codeBytes = stats.appBytes,
                        ),
                    )
                }
            } catch (_: Exception) {
                // The package may have been removed between listing and querying.
            }
        }
        return out
            .sortedByDescending { it.dataBytes + it.cacheBytes + it.codeBytes }
            .take(TOP_STORAGE_APPS)
    }

    private fun readUidNetwork(): Pair<Long, Long> {
        if (!hasUsageAccess()) return 0L to 0L
        val manager =
            context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
                ?: return 0L to 0L
        val uid = Process.myUid()
        val now = System.currentTimeMillis()
        var rx = 0L
        var tx = 0L
        for (type in intArrayOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
            try {
                val stats = manager.queryDetailsForUid(type, null, 0L, now, uid)
                try {
                    val bucket = NetworkStats.Bucket()
                    while (stats.hasNextBucket()) {
                        stats.getNextBucket(bucket)
                        rx += bucket.rxBytes
                        tx += bucket.txBytes
                    }
                } finally {
                    stats.close()
                }
            } catch (_: Exception) {
                // A network type may be unavailable; the other still counts.
            }
        }
        return rx to tx
    }

    private fun readInstalledApps(): Pair<Int, List<String>> {
        val packages =
            try {
                context.packageManager.getInstalledPackages(0)
            } catch (_: Exception) {
                return 0 to emptyList()
            }
        val names = packages.map { it.packageName }.sorted()
        return names.size to names.take(INSTALLED_PACKAGE_LIMIT)
    }

    // --- Helpers -------------------------------------------------------------

    private fun rate(
        current: Long,
        previous: Long,
        elapsedSec: Double,
    ): Double {
        if (elapsedSec <= 0 || previous <= 0 || current < previous) return 0.0
        return (current - previous) / elapsedSec
    }

    private fun readText(path: String): String? =
        try {
            val file = File(path)
            if (file.canRead()) file.readText() else null
        } catch (_: Exception) {
            null
        }
}
