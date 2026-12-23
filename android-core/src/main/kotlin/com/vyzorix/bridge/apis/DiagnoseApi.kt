package com.vyzorix.bridge.apis

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * A readiness report for this device: who it is, what the agent may do, and what is
 * missing.
 *
 * ## Why this exists
 *
 * Every new device so far has been diagnosed by hand — read the fingerprint, check
 * whether the vendor blocked ADB, find out whether logcat is readable, discover that
 * installs need one tap, notice that a background activity start is dropped. That
 * checklist is the same each time and it belongs in the agent, not in a human's
 * notes.
 *
 * ## Read-only, and it does not ask for anything
 *
 * This API never requests a permission, never opens a Settings screen and never
 * escalates. It reports what is true now, plus the exact Settings screen that would
 * close each gap, so the *decision* stays with the person holding the device. That
 * split is deliberate: a diagnostic that also acts is a diagnostic you cannot trust
 * to be honest about the starting state.
 *
 * Every gap carries an `action` string naming the screen, and `verdict` is `ready`
 * only when nothing is missing. A device with gaps is `degraded`, never `ready`.
 *
 * No runtime permission.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object DiagnoseApi : ApiHandler {

    const val NAME = "diagnose"

    override fun handle(call: ApiCall): ApiOutcome {
        val context = call.context
        val gaps = JSONArray()

        val identity = identity(context)
        val runtime = runtime(context)
        val grants = grants(context, gaps)
        val storage = storage(context, gaps)
        val execution = execution(context, gaps)

        return ApiOutcome.ok(
            JSONObject()
                .put("verdict", if (gaps.length() == 0) "ready" else "degraded")
                .put("gapCount", gaps.length())
                .put("gaps", gaps)
                .put("identity", identity)
                .put("runtime", runtime)
                .put("grants", grants)
                .put("storage", storage)
                .put("execution", execution),
        )
    }

    private fun identity(context: Context): JSONObject {
        val pm = context.packageManager

        return JSONObject()
            .put("fingerprint", Build.FINGERPRINT)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("release", Build.VERSION.RELEASE)
            .put("securityPatch", Build.VERSION.SECURITY_PATCH.orEmpty())
            .put("ownPackage", context.packageName)
            .put("ownVersion", ownVersion(pm, context.packageName))
            .put("installer", installerOf(pm, context.packageName))
    }

    private fun runtime(context: Context): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

        return JSONObject()
            .put("selinuxEnforcing", selinuxEnforcing())
            .put("lowRamDevice", am?.isLowRamDevice ?: false)
            .put("memoryClassMb", am?.memoryClass ?: 0)
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("bootId", bootId())
            .put("bootCount", bootCount())
            .put("freeDataBytes", StatFs(context.filesDir.absolutePath).availableBytes)
    }

    /**
     * The grants the agent's own features depend on.
     *
     * Each check is the platform's own answer, not an inference: `checkSelfPermission`
     * for runtime permissions, the app-op for the two the platform models that way,
     * and the dedicated helpers where one exists.
     */
    private fun grants(
        context: Context,
        gaps: JSONArray,
    ): JSONObject {
        val states = grantStates(context)

        for (gap in GRANT_GAPS) {
            if (states.optBoolean(gap.key, false)) continue

            gaps.put(gap(gap.key, gap.detail, gap.action))
        }

        return states
    }

    /** The current state of every grant the agent's own features depend on. */
    private fun grantStates(context: Context): JSONObject {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

        return JSONObject()
            .put("notifications", notificationManager?.areNotificationsEnabled() ?: false)
            .put("usageAccess", hasAppOp(context, AppOpsManager.OPSTR_GET_USAGE_STATS))
            .put(
                "readLogs",
                context.checkSelfPermission(Manifest.permission.READ_LOGS) ==
                    PackageManager.PERMISSION_GRANTED,
            ).put(
                "batteryUnrestricted",
                power?.isIgnoringBatteryOptimizations(context.packageName) ?: false,
            ).put(
                "allFiles",
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    Environment.isExternalStorageManager(),
            ).put("writeSecureSettings", Settings.System.canWrite(context))
            .put("installPackages", context.packageManager.canRequestPackageInstalls())
            .put("accessibilityEnabled", accessibilityEnabled(context))
    }

    /** One grant that is missing, and the screen that changes it. */
    private class GrantGap(
        val key: String,
        val detail: String,
        val action: String,
    )

    private val GRANT_GAPS =
        listOf(
            GrantGap(
                "notifications",
                "no prompts can be shown, so every install waits silently",
                "Settings > Apps > Vyzorix > Notifications",
            ),
            GrantGap(
                "usageAccess",
                "exit reasons cover only this app's own processes",
                "Settings > Special app access > Usage access > Vyzorix",
            ),
            GrantGap(
                "readLogs",
                "logcat is limited to this app's own uid; system buffers are refused",
                "signature permission: install as a privileged app, or use the shell tier",
            ),
            GrantGap(
                "batteryUnrestricted",
                "the agent is subject to Doze and may be killed between polls",
                "Settings > Apps > Vyzorix > Battery > Unrestricted",
            ),
            GrantGap(
                "allFiles",
                "shared storage outside this app's own directory is unreadable",
                "Settings > Special app access > All files access > Vyzorix",
            ),
            GrantGap(
                "writeSecureSettings",
                "settings that need WRITE_SECURE_SETTINGS cannot be changed",
                "Settings > Apps > Vyzorix > Modify system settings",
            ),
            GrantGap(
                "installPackages",
                "package_install cannot start a session at all",
                "Settings > Special app access > Install unknown apps > Vyzorix",
            ),
            GrantGap(
                "accessibilityEnabled",
                "ui_read and ui_tap cannot see or act on the screen, and the agent has " +
                    "no way to start before the user opens it",
                "Settings > Accessibility > Vyzorix",
            ),
        )

    private fun storage(
        context: Context,
        gaps: JSONArray,
    ): JSONObject {
        val dataFree = StatFs(context.filesDir.absolutePath).availableBytes
        val external = Environment.getExternalStorageDirectory()

        if (dataFree < LOW_STORAGE_BYTES) {
            gaps.put(
                gap(
                    "storage",
                    "less than ${LOW_STORAGE_BYTES / (1024 * 1024)} MiB free in app storage; " +
                        "evidence bundles may not fit",
                    "free space on the device",
                ),
            )
        }

        return JSONObject()
            .put("dataFreeBytes", dataFree)
            .put("dataTotalBytes", StatFs(context.filesDir.absolutePath).totalBytes)
            .put("externalState", Environment.getExternalStorageState())
            .put(
                "externalFreeBytes",
                runCatching { StatFs(external.absolutePath).availableBytes }
                    .getOrDefault(-1L),
            )
    }

    /**
     * What execution is possible, as a matrix rather than a single verdict.
     *
     * `execFromAppData` is the W^X rule: from Android 10 an app whose `targetSdk` is 29
     * or higher may not execute a file it wrote into its own data directory. That is
     * why a pushed binary cannot simply be run, and it is reported here instead of
     * being discovered as a silent failure.
     */
    private fun execution(
        context: Context,
        gaps: JSONArray,
    ): JSONObject {
        val appProcess =
            listOf("/system/bin/app_process64", "/system/bin/app_process")
                .map { File(it) }
                .firstOrNull { it.exists() }
        val shell = File("/system/bin/sh")
        val su = SU_PATHS.map { File(it) }.firstOrNull { it.exists() }
        // W^X is a platform rule from Android 10 and a targetSdk rule from 29: a device
        // that predates Q never applies it, whatever the app targets. `exec_probe` states
        // the same rule and the two must not disagree.
        val targetSdk = context.applicationInfo.targetSdkVersion
        val execFromAppData =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || targetSdk < WX_TARGET_SDK

        if (appProcess == null) {
            gaps.put(
                gap(
                    "app_process",
                    "no app_process binary, so a dex cannot be started as this uid",
                    "nothing to grant; use the shell tier",
                ),
            )
        }

        return JSONObject()
            .put("appProcess", appProcess?.path ?: JSONObject.NULL)
            .put("appProcessExecutable", appProcess?.canExecute() ?: false)
            .put("shell", shell.path)
            .put("shellExecutable", shell.canExecute())
            .put("su", su?.path ?: JSONObject.NULL)
            .put("execFromAppData", execFromAppData)
            .put(
                "execFromAppDataReason",
                if (execFromAppData) {
                    "targetSdk ${context.applicationInfo.targetSdkVersion} predates the W^X rule"
                } else {
                    "targetSdk ${context.applicationInfo.targetSdkVersion}: files this app " +
                        "wrote to its data directory are not executable"
                },
            ).put("adbEnabled", adbEnabled(context))
            .put("adbBlockedByPolicy", adbBlockedByPolicy())
    }

    /** Whether the user has switched Developer options / USB debugging on. */
    private fun adbEnabled(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1

    /**
     * Whether ADB is blocked by policy rather than merely switched off.
     *
     * An OEM lock sets a persistent property and removes the Developer options entry;
     * the difference matters because one is a user setting and the other is a device
     * policy no user can change. Reporting them as one boolean conflated the two and
     * made a device that had simply not enabled debugging look locked.
     */
    private fun adbBlockedByPolicy(): Boolean {
        val blockAdb =
            runCatching {
                val clazz = Class.forName("android.os.SystemProperties")
                val get = clazz.getMethod("get", String::class.java, String::class.java)
                (get.invoke(null, "persist.sys.hmd.block_adb", "") as? String).orEmpty()
            }.getOrDefault("")

        return blockAdb == "1"
    }

    /**
     * The current state of one grant, for `escalation_assist` to report after opening a
     * Settings screen. The grant names match that API's argument.
     */
    fun grantState(
        context: Context,
        grant: String,
    ): Boolean =
        when (grant) {
            "usage_access" -> hasAppOp(context, AppOpsManager.OPSTR_GET_USAGE_STATS)
            "notifications" ->
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.areNotificationsEnabled() ?: false
            "all_files" ->
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    Environment.isExternalStorageManager()
            "write_settings" -> Settings.System.canWrite(context)
            "battery" ->
                (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.isIgnoringBatteryOptimizations(context.packageName) ?: false
            "install_packages" -> context.packageManager.canRequestPackageInstalls()
            "accessibility" -> accessibilityEnabled(context)
            else -> false
        }

    private fun hasAppOp(
        context: Context,
        op: String,
    ): Boolean {
        val appOps =
            context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return false
        val mode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(op, android.os.Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(op, android.os.Process.myUid(), context.packageName)
            }

        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun accessibilityEnabled(context: Context): Boolean {
        val enabled =
            Settings.Secure
                .getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ).orEmpty()

        return enabled.contains(context.packageName)
    }

    private fun selinuxEnforcing(): Boolean =
        runCatching { File("/sys/fs/selinux/enforce").readText().trim() == "1" }
            .getOrDefault(false)

    private fun bootId(): String =
        runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrDefault("")

    private fun bootCount(): Int =
        runCatching {
            File("/proc/sys/kernel/boot_count").readText().trim().toIntOrNull()
        }.getOrNull()
            ?: runCatching {
                val clazz = Class.forName("android.os.SystemProperties")
                val get = clazz.getMethod("getInt", String::class.java, Int::class.java)
                get.invoke(null, "ro.boot.boot_count", 0) as Int
            }.getOrDefault(0)

    private fun ownVersion(
        pm: PackageManager,
        packageName: String,
    ): String =
        runCatching {
            val info = pm.getPackageInfo(packageName, 0)
            info.versionName.orEmpty()
        }.getOrDefault("")

    /**
     * Who installed this package, or "" when the platform will not say.
     *
     * `getInstallSourceInfo` is API 30; before that the answer is the deprecated
     * `getInstallerPackageName`, which is why both branches exist rather than one
     * unguarded call that throws `NoSuchMethodError` on the devices this app targets.
     */
    private fun installerOf(
        pm: PackageManager,
        packageName: String,
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return runCatching {
                pm.getInstallSourceInfo(packageName).installingPackageName.orEmpty()
            }.getOrDefault("")
        }

        @Suppress("DEPRECATION")
        return runCatching { pm.getInstallerPackageName(packageName).orEmpty() }
            .getOrDefault("")
    }

    private fun gap(
        id: String,
        detail: String,
        action: String,
    ): JSONObject =
        JSONObject()
            .put("id", id)
            .put("detail", detail)
            .put("action", action)

    private const val LOW_STORAGE_BYTES = 256L * 1024 * 1024

    /** The targetSdk from which W^X denies `execve` of a file the app wrote itself. */
    private const val WX_TARGET_SDK = 29

    private val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su")
}
