package com.vyzorix.bridge.apis

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * What execution is possible on this device, route by route.
 *
 * ## Why this exists
 *
 * Every way of running code that is not this app's own dex is a guess until it is
 * tried: whether `app_process` may be started, whether a file in the app's data
 * directory is executable, whether shared storage is mounted `noexec`, whether
 * `run-as` or `su` exist at all, whether ADB is blocked by policy or merely switched
 * off. Discovering that one silent failure at a time is how an afternoon disappears.
 *
 * Each route is reported with the **evidence** behind its verdict — a path and its
 * executable bit, a mount option, a `targetSdk` rule, or the observed exit of a
 * probe — so the answer can be checked rather than believed. A route that cannot be
 * tested says so instead of guessing.
 *
 * ## What it will not do
 *
 * It does not escalate and it does not prepare an escalation: no file is written to
 * become executable, no `su` is used to change anything, and no permission is
 * requested. The live probes are opt-in (`live=true`) because they start processes;
 * with `live=false` — the default — every verdict is derived from state that is
 * already readable.
 *
 * `diagnose` reports the same question in one line. This is the matrix behind it.
 *
 * No runtime permission.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object ExecProbeApi : ApiHandler {

    const val NAME = "exec_probe"

    override fun handle(call: ApiCall): ApiOutcome {
        val context = call.context
        val live = booleanArg(call.args["live"], default = false)
        val targetSdk = context.applicationInfo.targetSdkVersion
        val routes = JSONArray()

        routes.put(systemShell(live))
        routes.put(appProcess(live))
        routes.put(appDataExec(targetSdk))
        routes.put(sharedStorageExec())
        routes.put(runAs(context, live))
        routes.put(su(live))
        routes.put(adbShell(context))

        val allowed =
            (0 until routes.length()).count {
                routes.getJSONObject(it).optString("verdict") == "allowed"
            }

        return ApiOutcome.ok(
            JSONObject()
                .put("live", live)
                .put("targetSdk", targetSdk)
                .put("uid", android.os.Process.myUid())
                .put("selinuxContext", read("/proc/self/attr/current"))
                .put("routes", routes)
                .put("allowedCount", allowed)
                .put("mounts", mounts(context)),
        )
    }

    /** `/system/bin/sh` is executable by every app; it is the baseline that must work. */
    private fun systemShell(live: Boolean): JSONObject {
        val shell = File("/system/bin/sh")

        return route("system_shell", shell, live) {
            run(listOf(shell.path, "-c", "echo exec-probe"))
        }
    }

    /**
     * `app_process` — the way a dex is started outside an app, and the basis of the
     * Shizuku-style routes.
     *
     * The probe starts it with no class argument on purpose: the question is whether
     * the kernel lets this uid execute the binary at all, and a usage or runtime
     * complaint answers that just as well as a successful run. `EACCES` means no.
     */
    private fun appProcess(live: Boolean): JSONObject {
        val binary =
            listOf("/system/bin/app_process64", "/system/bin/app_process")
                .map { File(it) }
                .firstOrNull { it.exists() }
                ?: return JSONObject()
                    .put("route", "app_process")
                    .put("verdict", "unavailable")
                    .put("evidence", "no app_process binary in /system/bin")

        return route("app_process", binary, live) { run(listOf(binary.path)) }
    }

    /**
     * Executing a file this app wrote into its own data directory.
     *
     * Deterministic from `targetSdk`, so nothing is written to test it: from Android
     * 10 an app targeting 29 or higher may not `execve` a file in its own home, and
     * SELinux enforces it for the `untrusted_app` domain.
     */
    private fun appDataExec(targetSdk: Int): JSONObject {
        val blocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && targetSdk >= WX_TARGET_SDK

        return JSONObject()
            .put("route", "app_data_exec")
            .put("verdict", if (blocked) "denied" else "allowed")
            .put(
                "evidence",
                if (blocked) {
                    "targetSdk $targetSdk >= 29 on API ${Build.VERSION.SDK_INT}: W^X denies " +
                        "execve of files this app wrote to its data directory"
                } else {
                    "targetSdk $targetSdk: the W^X rule does not apply, but the file must " +
                        "also carry an executable bit"
                },
            )
    }

    /** Shared storage: reported from the mount, because the rule is the mount option. */
    private fun sharedStorageExec(): JSONObject {
        val mount = mountFor("/storage/emulated")

        return JSONObject()
            .put("route", "shared_storage_exec")
            .put("verdict", if (mount.optBoolean("noexec")) "denied" else "unknown")
            .put(
                "evidence",
                if (mount.optBoolean("noexec")) {
                    "${mount.optString("mountPoint")} is mounted noexec"
                } else {
                    "${mount.optString("mountPoint")} is not noexec, but shared storage is " +
                        "labelled media_rw_data_file and untrusted_app cannot execute it"
                },
            )
    }

    /** `run-as`: only for a debuggable package, which this build is not. */
    private fun runAs(
        context: Context,
        live: Boolean,
    ): JSONObject {
        val debuggable =
            context.applicationInfo.flags and
                android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val binary = File("/system/bin/run-as")

        if (!debuggable) {
            return JSONObject()
                .put("route", "run_as")
                .put("verdict", "denied")
                .put("evidence", "this package is not debuggable, so run-as refuses it")
        }

        return route("run_as", binary, live) {
            run(listOf(binary.path, context.packageName, "id"))
        }
    }

    /** `su`: presence is the evidence; the live probe only confirms it answers. */
    private fun su(live: Boolean): JSONObject {
        val binary =
            SU_PATHS.map { File(it) }.firstOrNull { it.exists() }
                ?: return JSONObject()
                    .put("route", "su")
                    .put("verdict", "unavailable")
                    .put("evidence", "no su binary at ${SU_PATHS.joinToString(", ")}")

        return route("su", binary, live) { run(listOf(binary.path, "-c", "id")) }
    }

    /**
     * The device's own `adb shell`, which is the tier that unlocks tombstones, the full
     * logcat and package management.
     */
    private fun adbShell(context: Context): JSONObject {
        val enabled =
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.ADB_ENABLED,
                0,
            ) == 1
        val blockedByPolicy = vendorBlockedAdb()

        return JSONObject()
            .put("route", "adb_shell")
            .put("verdict", if (enabled && !blockedByPolicy) "available" else "denied")
            .put(
                "evidence",
                when {
                    blockedByPolicy -> "ADB is blocked by device policy (a persistent vendor flag)"
                    enabled -> "adb_enabled=1"
                    else -> "adb_enabled=0; Developer options is off or hidden"
                },
            )
    }

    /** A route whose verdict is whatever its live probe observed. */
    private fun route(
        name: String,
        binary: File,
        live: Boolean,
        probe: () -> Run,
    ): JSONObject {
        val result =
            JSONObject()
                .put("route", name)
                .put("path", binary.path)
                .put("exists", binary.exists())
                .put("executable", binary.canExecute())

        if (!binary.exists()) {
            return result.put("verdict", "unavailable").put("evidence", "${binary.path} is absent")
        }
        if (!binary.canExecute()) {
            return result
                .put(
                    "verdict",
                    "denied",
                ).put("evidence", "${binary.path} is not executable")
        }
        if (!live) {
            return result.put("verdict", "unknown").put(
                "evidence",
                "${binary.path} is executable; pass live=true to observe a run",
            )
        }

        val run = probe()

        return result
            .put("verdict", if (run.error == null) "allowed" else "denied")
            .put("exit", run.exit)
            .put("timedOut", run.timedOut)
            .put("output", run.output)
            .put("evidence", run.error ?: "started and exited ${run.exit}")
    }

    /** The mounts that decide the exec rules, resolved for the paths that matter. */
    private fun mounts(context: Context): JSONArray {
        val array = JSONArray()
        val interesting =
            listOf(
                "/",
                "/data",
                "/system",
                "/storage/emulated",
                context.filesDir.absolutePath,
                context.getExternalFilesDir(null)?.absolutePath.orEmpty(),
            ).filter { it.isNotEmpty() }

        for (path in interesting) {
            array.put(mountFor(path))
        }

        return array
    }

    /** The longest mount point that is a prefix of [path], with its exec-related flags. */
    private fun mountFor(path: String): JSONObject {
        val target = path.trimEnd('/').ifEmpty { "/" }
        val best =
            mountTable()
                .filter {
                    // The root mount's own prefix test is "/" + "/", which matches
                    // nothing, so it is stated separately.
                    target == it.mountPoint ||
                        it.mountPoint == "/" ||
                        target.startsWith(
                            it.mountPoint + "/",
                        )
                }.maxByOrNull { it.mountPoint.length }
                ?: return JSONObject()
                    .put("path", path)
                    .put("mountPoint", JSONObject.NULL)
                    .put("noexec", false)

        return JSONObject()
            .put("path", path)
            .put("mountPoint", best.mountPoint)
            .put("fileSystem", best.fileSystem)
            .put("noexec", best.noExec)
            .put("nosuid", best.noSuid)
    }

    private data class Mount(
        val mountPoint: String,
        val fileSystem: String,
        val noExec: Boolean,
        val noSuid: Boolean,
    )

    /**
     * `/proc/self/mountinfo`, as the pairs this API needs.
     *
     * Field 5 is the mount point and field 6 the mount options; the superblock options
     * after the `-` separator can carry `noexec` as well, so both are read. A malformed
     * line is skipped rather than failing the call.
     */
    private fun mountTable(): List<Mount> {
        val text =
            runCatching {
                File(
                    "/proc/self/mountinfo",
                ).readLines()
            }.getOrDefault(emptyList())

        return text.mapNotNull { line ->
            val fields = line.split(' ')
            val dash = fields.indexOf("-")
            if (fields.size < MOUNTINFO_MIN_FIELDS ||
                dash < 0 ||
                dash + 1 >= fields.size
            ) {
                return@mapNotNull null
            }

            val options =
                fields[MOUNTINFO_OPTIONS].split(',') +
                    fields.drop(dash + SEPARATOR_FIELDS).flatMap { it.split(',') }

            Mount(
                mountPoint = fields[MOUNTINFO_MOUNT_POINT].replace("\\040", " "),
                fileSystem = fields[dash + 1],
                noExec = "noexec" in options,
                noSuid = "nosuid" in options,
            )
        }
    }

    private data class Run(
        val exit: Int,
        val output: String,
        val timedOut: Boolean,
        val error: String?,
    )

    /**
     * Starts a process and observes it, bounded in time and output.
     *
     * The reader runs on its own thread so a process that writes more than the pipe
     * buffer cannot deadlock the wait, and the process is destroyed if it overruns:
     * a probe must never leave something running behind it.
     */
    private fun run(
        argv: List<String>,
        timeoutMs: Long = PROBE_TIMEOUT_MS,
    ): Run =
        try {
            val process = ProcessBuilder(argv).redirectErrorStream(true).start()
            val output = java.io.ByteArrayOutputStream()

            val reader =
                Thread {
                    runCatching {
                        process.inputStream.use { input ->
                            val buffer = ByteArray(1024)
                            while (output.size() < MAX_OUTPUT) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                // The reader runs on its own thread and the caller reads
                                // this buffer after a bounded join, so it is synchronised
                                // rather than left to chance.
                                synchronized(output) { output.write(buffer, 0, read) }
                            }
                        }
                    }
                }
            reader.isDaemon = true
            reader.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(READER_JOIN_MS)

            Run(
                exit = if (finished) process.exitValue() else -1,
                output =
                    synchronized(output) {
                        output.toString(Charsets.UTF_8.name()).trim().take(MAX_OUTPUT)
                    },
                timedOut = !finished,
                error = null,
            )
        } catch (t: Throwable) {
            Run(
                exit = -1,
                output = "",
                timedOut = false,
                error = "${t.javaClass.simpleName}: ${t.message}",
            )
        }

    private fun vendorBlockedAdb(): Boolean {
        val value =
            runCatching {
                val clazz = Class.forName("android.os.SystemProperties")
                val get = clazz.getMethod("get", String::class.java, String::class.java)
                get.invoke(null, "persist.sys.hmd.block_adb", "") as? String
            }.getOrNull()

        return value == "1"
    }

    private fun read(path: String): String =
        runCatching { File(path).readText().trim() }.getOrDefault("")

    private const val PROBE_TIMEOUT_MS = 3000L
    private const val MAX_OUTPUT = 2048

    /** How long the output reader gets to finish after its process has gone. */
    private const val READER_JOIN_MS = 500L

    /** The targetSdk from which W^X denies `execve` of a file the app wrote itself. */
    private const val WX_TARGET_SDK = 29

    /**
     * `/proc/self/mountinfo` field positions: 0 id, 1 parent, 2 major:minor, 3 root,
     * 4 mount point, 5 mount options, 6+ optional fields, then `-` and the superblock.
     */
    private const val MOUNTINFO_MIN_FIELDS = 7
    private const val MOUNTINFO_MOUNT_POINT = 4
    private const val MOUNTINFO_OPTIONS = 5
    private const val SEPARATOR_FIELDS = 3

    private val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su")
}
