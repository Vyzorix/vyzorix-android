package com.vyzorix.bridge.apis

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject

/**
 * Whether this device can afford to do work right now.
 *
 * Heavy work — hashing a filesystem, collecting evidence, uploading — is what makes a
 * 2 GB Go device kill the agent that is doing it. This gate reads the three states that
 * predict that (thermal, battery, memory) plus storage headroom, and returns the
 * reasons, so a deferral can be explained instead of looking like a failure.
 *
 * It is advisory: a caller may proceed anyway, and `light` work is never blocked.
 */
internal object ResourceGate {
    enum class Work { LIGHT, HEAVY }

    private const val LOW_BATTERY_PERCENT = 15
    private const val LOW_MEMORY_BYTES = 96L * 1024 * 1024
    private const val LOW_STORAGE_BYTES = 128L * 1024 * 1024

    data class Verdict(
        val allow: Boolean,
        val reasons: List<String>,
    ) {
        fun toJson(): JSONObject =
            JSONObject().put("allow", allow).put("reasons", JSONArray(reasons))
    }

    fun check(
        context: Context,
        work: Work,
    ): Verdict {
        if (work == Work.LIGHT) return Verdict(true, emptyList())

        val reasons = ArrayList<String>()

        thermal(context)?.let { reasons.add(it) }
        battery(context)?.let { reasons.add(it) }
        memory(context)?.let { reasons.add(it) }

        val free =
            runCatching {
                StatFs(
                    context.filesDir.absolutePath,
                ).availableBytes
            }.getOrDefault(0)
        if (free < LOW_STORAGE_BYTES) {
            reasons.add("storage: ${free / (1024 * 1024)} MiB free")
        }

        return Verdict(reasons.isEmpty(), reasons)
    }

    private fun thermal(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        val status = power.currentThermalStatus

        return if (status >= PowerManager.THERMAL_STATUS_SEVERE) "thermal: status $status" else null
    }

    private fun battery(context: Context): String? {
        val intent =
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val charging =
            intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) in
                setOf(
                    BatteryManager.BATTERY_STATUS_CHARGING,
                    BatteryManager.BATTERY_STATUS_FULL,
                )
        if (level < 0 || scale <= 0) return null

        val percent = level * 100 / scale

        return if (!charging &&
            percent <= LOW_BATTERY_PERCENT
        ) {
            "battery: $percent% and not charging"
        } else {
            null
        }
    }

    private fun memory(context: Context): String? {
        val am =
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)

        return when {
            info.lowMemory -> "memory: the platform reports low memory"
            info.availMem < LOW_MEMORY_BYTES ->
                "memory: ${info.availMem / (1024 * 1024)} MiB available"
            else -> null
        }
    }
}
