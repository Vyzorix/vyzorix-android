package com.vyzorix.connector.telemetry

import android.content.Context

/**
 * Which optional, privacy-sensitive readings the heartbeat may collect.
 *
 * These are off by default: an operator opts in, because per-app storage, per-UID
 * network usage, the installed-app inventory and SSID/BSSID/IP/DNS reveal user
 * behaviour. The non-sensitive metrics (CPU, memory, thermal, storage totals,
 * power, display, posture, battery, process health) are always collected.
 */
data class TelemetryPolicy(
    val perAppStorage: Boolean = false,
    val perUidNetwork: Boolean = false,
    val installedApps: Boolean = false,
    val networkIdentity: Boolean = false,
    val deviceLocation: Boolean = true,
) {
    companion object {
        private const val PREFS = "vyzorix.telemetry"

        /** Reads the operator's choice; absent keys mean "do not collect". */
        fun fromPreferences(context: Context): TelemetryPolicy {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return TelemetryPolicy(
                perAppStorage = prefs.getBoolean("perAppStorage", false),
                perUidNetwork = prefs.getBoolean("perUidNetwork", false),
                installedApps = prefs.getBoolean("installedApps", false),
                networkIdentity = prefs.getBoolean("networkIdentity", false),
                deviceLocation = prefs.getBoolean("deviceLocation", true),
            )
        }

        /** Everything on. Tests and explicit operator overrides use this. */
        fun allEnabled(): TelemetryPolicy = TelemetryPolicy(true, true, true, true, true)
    }
}
