package com.vyzorix.bridge.apis

import android.content.Context

/**
 * The one entry point the app module needs into the diagnostics internals.
 *
 * `DeviceEventLog` is internal to this module; the application class has to start it, so
 * that is exposed here rather than widening the whole log's visibility. Nothing else is
 * public: the log is read through `event_log`, `last_crash` and `watchdog_state`, which is
 * where the access rules live.
 */
object AgentDiagnostics {
    /** Call once per process start, before anything else that can fail. */
    fun ensureStarted(context: Context) {
        runCatching { DeviceEventLog.ensureStarted(context) }
    }
}
