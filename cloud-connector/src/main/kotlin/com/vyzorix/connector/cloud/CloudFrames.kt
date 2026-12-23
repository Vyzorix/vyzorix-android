package com.vyzorix.connector.cloud

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The JSON text frames that cross the device WebSocket.
 *
 * Field names are the server's exactly (`apps/api/internal/ws/inbound.go` and
 * `internal/domain/command/command_entity.go`). kotlinx.serialization is
 * configured to ignore unknown keys, because the server adds fields over time and
 * an older device must not fail on a frame it does not fully understand.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object CloudJson {
    val json: Json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }

    /**
     * The encoder for frames the device *sends*.
     *
     * `encodeDefaults = true` because every outbound frame carries a `type`
     * discriminator that has a default value; the config above drops defaults, so
     * using it silently omitted `type` and the server had nothing to route the frame
     * by. A field that decides how a frame is handled must never be optional on the
     * wire, so outbound frames use this encoder and inbound decoding uses [json].
     */
    val outbound: Json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
}

/**
 * A frame from the server. [type] is the discriminator; `telemetry` is handled by
 * the hub and everything else arrives at the dispatcher.
 *
 * [args] is deliberately not decoded here — the signature covers its exact bytes,
 * so the dispatcher reads the raw substring with [RawJson] and only parses it once
 * the signature is trusted.
 */
@Serializable
data class CommandFrame(
    @SerialName("type") val type: String = "",
    @SerialName("dispatchId") val dispatchId: String = "",
    @SerialName("command") val command: String = "",
    @SerialName("nonce") val nonce: String = "",
    @SerialName("signature") val signature: String = "",
    @SerialName("timestamp") val timestamp: Long = 0,
    // args is read from the raw text, not through this field; kept so an encoded
    // frame from a test carries the same shape.
    @SerialName("args") val args: JsonObject? = null,
)

/** The frame type that carries a signed config, distinct from a command. */
const val TYPE_DEVICE_CONFIG = "device_config"

/** The frame the server pushes to end a device-local lease (R-L-5). */
const val TYPE_LOCAL_REVOKE = "local_revoke"

/** The frame the device sends to report a command's terminal outcome. */
@Serializable
data class CommandResultFrame(
    @SerialName("type") val type: String = "command_result",
    @SerialName("dispatchId") val dispatchId: String,
    @SerialName("success") val success: Boolean,
    @SerialName("output") val output: String = "",
) {
    /**
     * The JSON the server routes on.
     *
     * Encoded with [CloudJson.outbound], which keeps defaults: `type` has a default
     * and the inbound config drops defaults, so using that config silently omitted
     * the discriminator and the server could not route the frame — every command
     * result was lost while the device believed it had reported it.
     */
    fun toJson(): String = CloudJson.outbound.encodeToString(this)
}

/** One thermal zone on the wire. */
@Serializable
data class ThermalZoneEntry(
    @SerialName("name") val name: String = "",
    @SerialName("tempC") val tempC: Double = 0.0,
)

/** One network interface's counters on the wire. */
@Serializable
data class NetworkInterfaceEntry(
    @SerialName("name") val name: String = "",
    @SerialName("rxBytes") val rxBytes: Long = 0,
    @SerialName("txBytes") val txBytes: Long = 0,
    @SerialName("rxErrors") val rxErrors: Long = 0,
    @SerialName("txErrors") val txErrors: Long = 0,
    @SerialName("rxDropped") val rxDropped: Long = 0,
    @SerialName("txDropped") val txDropped: Long = 0,
)

/** One app's storage footprint on the wire (privacy-gated). */
@Serializable
data class AppStorageEntry(
    @SerialName("packageName") val packageName: String = "",
    @SerialName("dataBytes") val dataBytes: Long = 0,
    @SerialName("cacheBytes") val cacheBytes: Long = 0,
    @SerialName("codeBytes") val codeBytes: Long = 0,
)

/**
 * A telemetry frame. Fields mirror the server's `TelemetryFrame`; every one but
 * `type` is optional, because a device reports what it has.
 */
@Serializable
data class TelemetryFrame(
    @SerialName("type") val type: String = "telemetry",
    @SerialName("timestamp") val timestamp: Long = 0,
    @SerialName("deviceId") val deviceId: String = "",
    @SerialName("uptime") val uptime: Long = 0,
    @SerialName("riskScore") val riskScore: Int = 0,
    @SerialName("audioMode") val audioMode: Int = 0,
    @SerialName("bufferLevel") val bufferLevel: Int = 0,
    @SerialName("thermalTemp") val thermalTemp: Double = 0.0,
    @SerialName("speakerOn") val speakerOn: Boolean = false,
    // --- Device metrics v2 (best-effort; zero when the platform cannot report) ---
    @SerialName("cpuPercent") val cpuPercent: Double = 0.0,
    @SerialName("cpuCores") val cpuCores: Int = 0,
    @SerialName("load1") val load1: Double = 0.0,
    @SerialName("load5") val load5: Double = 0.0,
    @SerialName("load15") val load15: Double = 0.0,
    @SerialName("procRunning") val procRunning: Int = 0,
    @SerialName("procTotal") val procTotal: Int = 0,
    @SerialName("memoryUsedBytes") val memoryUsedBytes: Long = 0,
    @SerialName("memoryTotalBytes") val memoryTotalBytes: Long = 0,
    @SerialName("memoryAvailableBytes") val memoryAvailableBytes: Long = 0,
    @SerialName("memoryPercent") val memoryPercent: Double = 0.0,
    @SerialName("swapUsedBytes") val swapUsedBytes: Long = 0,
    @SerialName("swapTotalBytes") val swapTotalBytes: Long = 0,
    @SerialName("appHeapUsedBytes") val appHeapUsedBytes: Long = 0,
    @SerialName("appHeapMaxBytes") val appHeapMaxBytes: Long = 0,
    @SerialName("appHeapPercent") val appHeapPercent: Double = 0.0,
    @SerialName("nativeHeapUsedBytes") val nativeHeapUsedBytes: Long = 0,
    @SerialName("nativeHeapTotalBytes") val nativeHeapTotalBytes: Long = 0,
    @SerialName("gpuPercent") val gpuPercent: Double = 0.0,
    @SerialName("gpuAvailable") val gpuAvailable: Boolean = false,
    @SerialName("batteryLevel") val batteryLevel: Int = 0,
    @SerialName("batteryCharging") val batteryCharging: Boolean = false,
    @SerialName("batteryTemperatureC") val batteryTemperatureC: Double = 0.0,
    @SerialName("batteryVoltageMv") val batteryVoltageMv: Int = 0,
    @SerialName("batteryHealth") val batteryHealth: String = "",
    @SerialName("batteryCurrentUa") val batteryCurrentUa: Int = 0,
    @SerialName("networkConnected") val networkConnected: Boolean = false,
    @SerialName("networkTransports") val networkTransports: String = "",
    @SerialName("networkValidated") val networkValidated: Boolean = false,
    @SerialName("networkRxBytes") val networkRxBytes: Long = 0,
    @SerialName("networkTxBytes") val networkTxBytes: Long = 0,
    @SerialName("networkRxBps") val networkRxBps: Long = 0,
    @SerialName("networkTxBps") val networkTxBps: Long = 0,
    @SerialName("networkLinkDownKbps") val networkLinkDownKbps: Int = 0,
    @SerialName("networkLinkUpKbps") val networkLinkUpKbps: Int = 0,
    @SerialName("networkUtilizationPercent") val networkUtilizationPercent: Double = 0.0,
    @SerialName("containerRxBytes") val containerRxBytes: Long = 0,
    @SerialName("containerTxBytes") val containerTxBytes: Long = 0,
    @SerialName("containerRxBps") val containerRxBps: Long = 0,
    @SerialName("containerTxBps") val containerTxBps: Long = 0,
    @SerialName("containerRxErrors") val containerRxErrors: Long = 0,
    @SerialName("containerTxErrors") val containerTxErrors: Long = 0,
    @SerialName("containerRxDropped") val containerRxDropped: Long = 0,
    @SerialName("containerTxDropped") val containerTxDropped: Long = 0,
    // --- Device metrics v2.1: thermal, CPU detail, storage, power, posture ---
    @SerialName("thermalStatus") val thermalStatus: Int = 0,
    @SerialName("thermalHeadroom") val thermalHeadroom: Double = 0.0,
    @SerialName("thermalZonesAvailable") val thermalZonesAvailable: Boolean = false,
    @SerialName("thermalZones") val thermalZones: List<ThermalZoneEntry> = emptyList(),
    @SerialName("cpuCorePercent") val cpuCorePercent: List<Double> = emptyList(),
    @SerialName("cpuFreqAvailable") val cpuFreqAvailable: Boolean = false,
    @SerialName("cpuFreqKHz") val cpuFreqKHz: List<Long> = emptyList(),
    @SerialName("storageDataFreeBytes") val storageDataFreeBytes: Long = 0,
    @SerialName("storageDataTotalBytes") val storageDataTotalBytes: Long = 0,
    @SerialName("storageEmulatedFreeBytes") val storageEmulatedFreeBytes: Long = 0,
    @SerialName("storageEmulatedTotalBytes") val storageEmulatedTotalBytes: Long = 0,
    @SerialName("powerSaveMode") val powerSaveMode: Boolean = false,
    @SerialName("deviceIdleMode") val deviceIdleMode: Boolean = false,
    @SerialName("interactive") val interactive: Boolean = false,
    @SerialName("displayWidthPx") val displayWidthPx: Int = 0,
    @SerialName("displayHeightPx") val displayHeightPx: Int = 0,
    @SerialName("displayDensityDpi") val displayDensityDpi: Int = 0,
    @SerialName("displayRefreshRateHz") val displayRefreshRateHz: Double = 0.0,
    @SerialName("lowRamDevice") val lowRamDevice: Boolean = false,
    @SerialName("deviceLocked") val deviceLocked: Boolean = false,
    @SerialName("rootDetected") val rootDetected: Boolean = false,
    @SerialName("selinuxEnforcing") val selinuxEnforcing: Boolean = false,
    @SerialName("emulator") val emulator: Boolean = false,
    // --- Battery detail ---
    @SerialName("batteryPlugged") val batteryPlugged: String = "",
    @SerialName("batteryTechnology") val batteryTechnology: String = "",
    @SerialName("batteryChargeCounterUah") val batteryChargeCounterUah: Int = 0,
    @SerialName("batteryEnergyCounterNwh") val batteryEnergyCounterNwh: Int = 0,
    // --- Extended memory / app health / own-process I/O ---
    @SerialName("memoryCachedBytes") val memoryCachedBytes: Long = 0,
    @SerialName("memoryBuffersBytes") val memoryBuffersBytes: Long = 0,
    @SerialName("memorySlabBytes") val memorySlabBytes: Long = 0,
    @SerialName("memoryDirtyBytes") val memoryDirtyBytes: Long = 0,
    @SerialName("memoryWritebackBytes") val memoryWritebackBytes: Long = 0,
    @SerialName("gcCount") val gcCount: Long = 0,
    @SerialName("gcTimeMs") val gcTimeMs: Long = 0,
    @SerialName("pssBytes") val pssBytes: Long = 0,
    @SerialName("rssBytes") val rssBytes: Long = 0,
    @SerialName("threadCount") val threadCount: Int = 0,
    @SerialName("processReadBytes") val processReadBytes: Long = 0,
    @SerialName("processWriteBytes") val processWriteBytes: Long = 0,
    // --- Network detail ---
    @SerialName("networkMetered") val networkMetered: Boolean = false,
    @SerialName("wifiRssiDbm") val wifiRssiDbm: Int = 0,
    @SerialName("wifiFrequencyMhz") val wifiFrequencyMhz: Int = 0,
    @SerialName("networkInterfaces") val networkInterfaces: List<NetworkInterfaceEntry> =
        emptyList(),
    // --- Privacy-gated (operator opt-in; empty/absent until granted) ---
    @SerialName("appStorageAvailable") val appStorageAvailable: Boolean = false,
    @SerialName("appStorage") val appStorage: List<AppStorageEntry> = emptyList(),
    @SerialName("uidNetworkAvailable") val uidNetworkAvailable: Boolean = false,
    @SerialName("uidNetworkRxBytes") val uidNetworkRxBytes: Long = 0,
    @SerialName("uidNetworkTxBytes") val uidNetworkTxBytes: Long = 0,
    @SerialName("installedAppsAvailable") val installedAppsAvailable: Boolean = false,
    @SerialName("installedAppCount") val installedAppCount: Int = 0,
    @SerialName("installedApps") val installedApps: List<String> = emptyList(),
    @SerialName("wifiIdentityAvailable") val wifiIdentityAvailable: Boolean = false,
    @SerialName("wifiSsid") val wifiSsid: String = "",
    @SerialName("wifiBssid") val wifiBssid: String = "",
    @SerialName("ipAddresses") val ipAddresses: String = "",
    @SerialName("dnsServers") val dnsServers: String = "",
    // --- Availability: distinguishes "blocked/unsupported" from a real 0/false ---
    @SerialName("cpuAvailable") val cpuAvailable: Boolean = false,
    @SerialName("loadAvailable") val loadAvailable: Boolean = false,
    @SerialName("containerNetworkAvailable") val containerNetworkAvailable: Boolean = false,
    @SerialName("selinuxAvailable") val selinuxAvailable: Boolean = false,
    @SerialName("latitude") val latitude: Double = 0.0,
    @SerialName("longitude") val longitude: Double = 0.0,
    @SerialName("locationAccuracyM") val locationAccuracyM: Double = 0.0,
    @SerialName("locationProvider") val locationProvider: String = "",
    @SerialName("locationCountry") val locationCountry: String = "",
    @SerialName("locationArea") val locationArea: String = "",
    @SerialName("locationAt") val locationAt: Long = 0,
    @SerialName("locationAvailable") val locationAvailable: Boolean = false,
    /**
     * The app version the device is currently running.
     *
     * Sent so the server's record of a device tracks what it is *now*, not what it
     * reported at enroll: an OTA update changes the version without a re-enroll, and
     * the server's `devices.app_version` would otherwise stay stale forever.
     */
    @SerialName("appVersion") val appVersion: String = "",
    /**
     * The config version the device actually holds, or 0 when it holds none.
     *
     * Read from `files/apps/installed.json`, which the applier writes only after an
     * apply completes — so this is what is running, not what was requested. The
     * server compares it to the config it expects; a difference is drift.
     */
    @SerialName("configVersion") val configVersion: Int = 0,
    /**
     * App name → a digest of the artifacts installed for it, so a drift that the
     * version cannot see (an app edited or replaced in place) is still visible.
     *
     * The algorithm is `InstalledStateStore.digest` and is duplicated server-side in
     * `deploy.AppStateDigest`; both must agree or every device reads as drifted.
     */
    @SerialName("appDigests") val appDigests: Map<String, String> = emptyMap(),
)

/** Coerces a non-finite float to zero: NaN and Infinity are not valid JSON. */
fun Double.finiteOrZero(): Double = if (isFinite()) this else 0.0

/**
 * The frame with every non-finite float replaced by zero.
 *
 * Some platforms return NaN from a metric they cannot compute — the Nokia C22's
 * `PowerManager.getThermalHeadroom` is the known one. kotlinx.serialization refuses
 * to encode NaN, and the resulting exception on the telemetry thread killed the
 * whole process, which then restarted, reported telemetry and died again. Sanitising
 * here means one uncomputable metric cannot take the agent down.
 */
@Suppress("LongMethod")
fun TelemetryFrame.sanitized(): TelemetryFrame =
    copy(
        thermalTemp = thermalTemp.finiteOrZero(),
        cpuPercent = cpuPercent.finiteOrZero(),
        load1 = load1.finiteOrZero(),
        load5 = load5.finiteOrZero(),
        load15 = load15.finiteOrZero(),
        memoryPercent = memoryPercent.finiteOrZero(),
        appHeapPercent = appHeapPercent.finiteOrZero(),
        gpuPercent = gpuPercent.finiteOrZero(),
        batteryTemperatureC = batteryTemperatureC.finiteOrZero(),
        networkUtilizationPercent = networkUtilizationPercent.finiteOrZero(),
        thermalHeadroom = thermalHeadroom.finiteOrZero(),
        displayRefreshRateHz = displayRefreshRateHz.finiteOrZero(),
        latitude = latitude.finiteOrZero(),
        longitude = longitude.finiteOrZero(),
        locationAccuracyM = locationAccuracyM.finiteOrZero(),
        cpuCorePercent = cpuCorePercent.map { it.finiteOrZero() },
        thermalZones = thermalZones.map { it.copy(tempC = it.tempC.finiteOrZero()) },
    )


/** Reads just the `type` of an inbound frame, without decoding the rest. */
@Suppress("SwallowedException")
fun frameTypeOf(raw: String): String? =
    try {
        (CloudJson.json.parseToJsonElement(raw) as? JsonObject)
            ?.get("type")
            ?.let { (it as? JsonPrimitive)?.content }
    } catch (e: Exception) {
        // The caller treats null as "not a frame it recognises" and drops it; the
        // exception carries nothing the caller can act on.
        null
    }
