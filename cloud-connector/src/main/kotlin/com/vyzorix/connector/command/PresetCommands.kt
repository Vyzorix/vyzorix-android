package com.vyzorix.connector.command

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import com.vyzorix.connector.cloud.NetworkMonitor
import com.vyzorix.service.CloudLinkProvider

/**
 * The three presets the console can push: a status read and two wakes.
 *
 * They are ordinary command executors, so the same code runs whether the frame
 * arrived over the WebSocket or over FCM. The FCM path is the interesting one: it
 * is how an operator reaches a device with no socket, which is the whole reason a
 * preset exists.
 */
object PresetCommands {
    const val STATUS = "DEVICE_STATUS"
    const val WAKE_UP = "WAKE_UP"
    const val WAKE_UP_UPDATER = "WAKE_UP_UPDATER"

    /** A snapshot of the device, as JSON in the command's output. */
    fun status(context: Context): CommandExecutor =
        CommandExecutor { _ -> CommandOutcome.ok(statusJson(context)) }

    /**
     * Forces the cloud link to reconnect.
     *
     * The reconnect runs on its own thread on purpose: over the WebSocket this
     * executor is called from the socket's read loop, and `stop()` joins that loop.
     * Calling it inline would deadlock the connection it is trying to revive.
     */
    fun wakeUp(): CommandExecutor =
        CommandExecutor { _ ->
            val link =
                CloudLinkProvider.get()
                    ?: return@CommandExecutor CommandOutcome.failed("cloud link is not installed")

            Thread {
                runCatching {
                    link.stop()
                    link.start()
                }.onFailure { Log.w(TAG, "wake: reconnect failed", it) }
            }.apply { name = "vyzorix-wake" }.start()

            CommandOutcome.ok("wake scheduled: socket reconnect requested")
        }

    /**
     * Wakes the device so its update path runs.
     *
     * The update check is driven by the connection (config poll and the OTA check on
     * connect), so a reconnect is the trigger. There is no separate update call to
     * make from here.
     */
    fun wakeUpdater(): CommandExecutor =
        CommandExecutor { _ ->
            val link =
                CloudLinkProvider.get()
                    ?: return@CommandExecutor CommandOutcome.failed("cloud link is not installed")

            Thread {
                runCatching {
                    link.stop()
                    link.start()
                }.onFailure { Log.w(TAG, "wake updater: reconnect failed", it) }
            }.apply { name = "vyzorix-wake-updater" }.start()

            CommandOutcome.ok("wake updater scheduled: reconnect triggers the update check")
        }

    @Suppress("SwallowedException")
    private fun statusJson(context: Context): String {
        val appVersion =
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull() ?: ""

        val battery =
            context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPercent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

        val probe = PresetHooks.lastProbe()

        return buildString {
            append('{')
            append("\"appVersion\":\"").append(escape(appVersion)).append("\",")
            append("\"uptimeMs\":").append(SystemClock.elapsedRealtime()).append(',')
            append("\"sdkInt\":").append(android.os.Build.VERSION.SDK_INT).append(',')
            append("\"device\":\"").append(escape(android.os.Build.MODEL)).append("\",")
            append("\"networkValidated\":").append(NetworkMonitor.isUp(context)).append(',')
            append("\"batteryPercent\":").append(batteryPercent).append(',')
            append("\"connectivityProbe\":").append(probe ?: "null")
            append('}')
        }
    }

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private const val TAG = "PresetCommands"
}

/**
 * Bridges the app module's connectivity probe into the connector's status executor.
 *
 * The probe needs OkHttp and the app's build config, both of which live above this
 * module; rather than widen the connector's dependency surface for one string, the
 * app installs a supplier at startup. Null (no probe yet) is reported as `null`, not
 * as "offline" — the two are different facts.
 */
object PresetHooks {
    @Volatile
    private var probeSupplier: (() -> String?)? = null

    fun installProbe(supplier: () -> String?) {
        probeSupplier = supplier
    }

    fun lastProbe(): String? = probeSupplier?.invoke()
}
