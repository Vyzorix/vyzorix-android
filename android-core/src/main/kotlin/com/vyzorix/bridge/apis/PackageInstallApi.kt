package com.vyzorix.bridge.apis

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Installs an APK, or a set of split APKs, that are already on the device.
 *
 * ## Why a session and not a shortcut
 *
 * `PackageInstaller` is the only install path an app has. It is silent when this app
 * owns the package — an update of itself, or of something it installed — and shows
 * the platform's own confirmation dialog otherwise, so the honest answer is
 * `pending_user` with the session id, never a false `installed`. The outcome arrives
 * later through [InstallResultReceiver], and [Action.SESSIONS] reports it.
 *
 * ## Actions
 *
 * The default is one call that does everything ([Action.INSTALL]), because that is
 * what a caller with a finished file wants. The individual steps exist for the cases
 * that call does not fit: a file too large to copy in one go ([Action.WRITE] with
 * `offset`/`length` streams it in pieces), an install that has to wait for a user to
 * be present ([Action.CREATE] then [Action.COMMIT] later), and cleanup after a
 * failure ([Action.ABANDON]).
 *
 * [Action.INSPECT] is the guard rail: it parses the archive without touching the
 * installer and reports what the platform would install — package, versions, signing
 * certificate digests, SDK bounds, splits — so a caller can decide before committing.
 * The `expected*` arguments turn that into a refusal: an install whose package name,
 * version code, APK digest or signer digest does not match is not started at all.
 *
 * ## Splits
 *
 * `path` may be a directory. Every `*.apk` in it becomes one entry in the session,
 * which is how a base APK plus its per-ABI and per-density splits are installed as
 * one package. The base APK is written first because the platform requires it.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SENSITIVE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object PackageInstallApi : ApiHandler {
    const val NAME = "package_install"

    private const val MAX_APK_BYTES = 512L * 1024 * 1024
    private const val DIGEST_BUFFER = 64 * 1024

    /** What the caller wants done. `install` is the default and covers the common case. */
    private enum class Action(
        val wire: String,
    ) {
        INSTALL("install"),
        INSPECT("inspect"),
        CREATE("create"),
        WRITE("write"),
        COMMIT("commit"),
        ABANDON("abandon"),
        SESSIONS("sessions"),
        ;

        companion object {
            fun of(value: String?): Action? =
                values().firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
        }
    }

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            when (val requested = call.args["action"]?.trim().orEmpty()) {
                "" -> Action.INSTALL
                else ->
                    Action.of(requested)
                        ?: return ApiOutcome.fail(
                            BridgeErrorKind.INVALID_ARGS,
                            "unknown action $requested; expected " +
                                Action.values().joinToString("|") { it.wire },
                        )
            }

        return when (action) {
            Action.SESSIONS -> sessions(call)
            Action.ABANDON -> abandon(call)
            Action.COMMIT -> commit(call)
            Action.WRITE -> write(call)
            else -> withArchive(call, action)
        }
    }

    /** The actions that need an archive: inspect it, or install from it. */
    private fun withArchive(
        call: ApiCall,
        action: Action,
    ): ApiOutcome {
        val resolved = resolve(call) ?: return invalidArchive(call)

        val summary = describe(call.context, resolved.base, resolved.archive, resolved.sources)
        val refusal = refusal(call, resolved.base, resolved.archive)
        if (refusal != null) return refusal

        if (action == Action.INSPECT || booleanArg(call.args["dryRun"], default = false)) {
            return ApiOutcome.ok(summary.put("result", "inspected"))
        }

        if (action == Action.CREATE) {
            return create(call, resolved.sources, summary)
        }

        return install(call, resolved.sources, summary)
    }

    /** The archive, parsed, plus the files that make it up. */
    private class Resolved(
        val base: File,
        val archive: android.content.pm.PackageInfo,
        val sources: List<File>,
    )

    /** Reads and parses the archive, or null when the path is not one. */
    private fun resolve(call: ApiCall): Resolved? {
        val sources = archiveSources(call) ?: return null
        val base = sources.firstOrNull() ?: return null
        val archive = parse(call.context, base) ?: return null

        return Resolved(base, archive, sources)
    }

    /**
     * The one-call install: create the session, write every entry, commit.
     *
     * A session that cannot be committed is abandoned on the way out. It holds the size
     * it reserved until the package manager expires it, which on a device already short
     * of space is the failure that follows the first one.
     */
    private fun install(
        call: ApiCall,
        sources: List<File>,
        summary: JSONObject,
    ): ApiOutcome {
        val created = create(call, sources, summary)
        val sessionId =
            created.json
                ?.let { runCatching { JSONObject(it).optInt("sessionId", -1) }.getOrNull() }
                ?.takeIf { it >= 0 }
                ?: return created

        val written = writeEntries(call, sessionId, sources)
        if (written != null) {
            abandonQuietly(call.context, sessionId)

            return written
        }

        val committed = commitSession(call, sessionId, summary)
        if (committed.error != null) abandonQuietly(call.context, sessionId)

        return committed
    }

    /** The APKs to install: the file itself, or every `*.apk` in the directory. */
    private fun archiveSources(call: ApiCall): List<File>? {
        val path = call.args["path"]?.trim().orEmpty()
        if (path.isEmpty()) return null

        val target = File(path)
        if (target.isDirectory) {
            val apks =
                runCatching { target.listFiles { f -> f.isFile && f.name.endsWith(".apk") } }
                    .getOrNull()
                    ?.let { orderBaseFirst(call.context, it.toList()) }
                    .orEmpty()

            return apks.ifEmpty { null }
        }

        return if (target.isFile) listOf(target) else null
    }

    /**
     * The base APK first, then the splits.
     *
     * The platform requires the base to be written into the session before any split, and
     * a name heuristic ("base*.apk") misses an archive whose base is called something
     * else. The archive's own manifest answers it: a split declares split names, the base
     * declares none.
     */
    private fun orderBaseFirst(
        context: Context,
        apks: List<File>,
    ): List<File> {
        fun isSplit(file: File): Boolean =
            runCatching { parse(context, file)?.splitNames?.isNotEmpty() == true }
                .getOrDefault(false)

        return apks.sortedWith(
            compareBy({ isSplit(it) }, { if (it.name.startsWith("base")) 0 else 1 }, { it.name }),
        )
    }

    private fun invalidArchive(call: ApiCall): ApiOutcome =
        ApiOutcome.fail(
            BridgeErrorKind.INVALID_ARGS,
            "${call.args["path"]} is not a readable APK file or a directory of them",
        )

    /** The archive's own description, without touching the installer. */
    private fun describe(
        context: Context,
        base: File,
        archive: android.content.pm.PackageInfo,
        sources: List<File>,
    ): JSONObject {
        val pm = context.packageManager
        val installed = runCatching { pm.getPackageInfo(archive.packageName, 0) }.getOrNull()
        val signers = signerDigests(archive)

        return JSONObject()
            .put("package", archive.packageName)
            .put("label", labelOf(pm, archive, base))
            .put("versionName", archive.versionName.orEmpty())
            .put("versionCode", versionCodeOf(archive))
            .put("installedVersionCode", installed?.let { versionCodeOf(it) } ?: JSONObject.NULL)
            .put("update", installed != null)
            .put("installedSignerMatches", installed == null || signerDigests(installed) == signers)
            .put("signerSha256", JSONArray(signers))
            .put("minSdk", archive.applicationInfo?.minSdkVersion ?: 0)
            .put("targetSdk", archive.applicationInfo?.targetSdkVersion ?: 0)
            .put(
                "system",
                archive.applicationInfo?.flags?.and(ApplicationInfo.FLAG_SYSTEM) != 0,
            ).put("splits", JSONArray(sources.map { it.name }))
            .put("path", base.path)
            .put("size", sources.sumOf { it.length() })
            .put("sha256", sha256(base))
    }

    /**
     * The `expected*` arguments, as a refusal or null.
     *
     * A digest check that fails is the one case worth refusing outright: the caller
     * said what it meant to install, and this is not it.
     */
    private fun refusal(
        call: ApiCall,
        base: File,
        archive: android.content.pm.PackageInfo,
    ): ApiOutcome? {
        call.args["expectedPackage"]?.trim()?.takeIf { it.isNotEmpty() }?.let { expected ->
            if (!expected.equals(archive.packageName, ignoreCase = true)) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "expected package $expected but the archive is ${archive.packageName}",
                )
            }
        }

        call.args["expectedVersionCode"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            // A non-numeric expectation is a caller mistake, and silently skipping the
            // check would install whatever the archive happens to be.
            val expected =
                raw.toLongOrNull()
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "expectedVersionCode must be a number, was $raw",
                    )
            if (expected != versionCodeOf(archive)) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "expected version code $expected but the archive is ${versionCodeOf(archive)}",
                )
            }
        }

        call.args["expectedSha256"]?.trim()?.takeIf { it.isNotEmpty() }?.let { expected ->
            val actual = sha256(base)
            if (!expected.equals(actual, ignoreCase = true)) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "sha256 mismatch: expected $expected, archive is $actual",
                )
            }
        }

        // A self-update must carry the same signing certificate as the running app.
        // The platform enforces this too, but a refusal here is explicit rather than a
        // generic installer failure, and it applies even when the caller supplied no
        // expectation at all.
        if (archive.packageName == call.context.packageName) {
            @Suppress("DEPRECATION")
            val flags =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    PackageManager.GET_SIGNING_CERTIFICATES
                } else {
                    PackageManager.GET_SIGNATURES
                }
            val installed =
                runCatching {
                    call.context.packageManager.getPackageInfo(archive.packageName, flags)
                }.getOrNull()
            if (installed != null && signerDigests(installed) != signerDigests(archive)) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "self-update signer does not match the installed app",
                )
            }
        }

        call.args["expectedSignerSha256"]?.trim()?.takeIf { it.isNotEmpty() }?.let { expected ->
            val signers = signerDigests(archive)
            if (signers.none { it.equals(expected, ignoreCase = true) }) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "signer mismatch: expected $expected, archive signers are $signers",
                )
            }
        }

        return null
    }

    /** Opens a session sized for every entry; the caller then writes and commits. */
    private fun create(
        call: ApiCall,
        sources: List<File>,
        summary: JSONObject,
    ): ApiOutcome {
        val context = call.context
        val mode =
            if (call.args["mode"]?.trim().equals("inherit", ignoreCase = true)) {
                PackageInstaller.SessionParams.MODE_INHERIT_EXISTING
            } else {
                PackageInstaller.SessionParams.MODE_FULL_INSTALL
            }

        val params = PackageInstaller.SessionParams(mode)
        params.setSize(sources.sumOf { it.length() })
        installLocation(call.args["installLocation"])?.let { params.setInstallLocation(it) }

        return try {
            val sessionId = context.packageManager.packageInstaller.createSession(params)
            ApiOutcome.ok(summary.put("result", "created").put("sessionId", sessionId))
        } catch (t: Throwable) {
            ApiOutcome.fail(
                BridgeErrorKind.INTERNAL,
                "createSession failed: ${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    /** `write`: stream one entry, or a byte range of it, into an existing session. */
    private fun write(call: ApiCall): ApiOutcome {
        val sessionId =
            call.args["sessionId"]?.trim()?.toIntOrNull()
                ?: return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "sessionId is required")

        val sources = archiveSources(call) ?: return invalidArchive(call)
        val offset = call.args["offset"]?.trim()?.toLongOrNull() ?: 0L
        val length = call.args["length"]?.trim()?.toLongOrNull() ?: 0L

        if (offset == 0L && length == 0L) {
            val failure = writeEntries(call, sessionId, sources)

            return failure ?: ApiOutcome.ok(
                JSONObject().put("result", "written").put("sessionId", sessionId),
            )
        }

        // A range addresses one entry. With several in the session there is no way to say
        // which one was meant, and guessing would write a split into the base's slot.
        if (sources.size > 1) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "offset/length address one APK, but ${sources.size} are in the session; " +
                    "pass the file itself as path",
            )
        }

        val file = sources.first()
        if (file.length() > MAX_APK_BYTES) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "${file.name} is larger than ${MAX_APK_BYTES / (1024 * 1024)} MiB",
            )
        }
        if (offset < 0 || offset > file.length()) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "offset $offset is outside ${file.name} (${file.length()} bytes)",
            )
        }
        val count =
            if (length >
                0
            ) {
                minOf(length, file.length() - offset)
            } else {
                file.length() - offset
            }

        return try {
            val installer = call.context.packageManager.packageInstaller
            installer.openSession(sessionId).use { session ->
                file.inputStream().use { input ->
                    // `skip` is allowed to skip fewer bytes than asked, and a partial skip
                    // here writes the wrong range into the APK — which fails much later,
                    // as an unparsable archive, with nothing pointing back at this line.
                    skipFully(input, offset)
                    session.openWrite(file.name, offset, count).use { output ->
                        copyBounded(input, output, count)
                        session.fsync(output)
                    }
                }
            }

            ApiOutcome.ok(
                JSONObject()
                    .put("result", "written")
                    .put("sessionId", sessionId)
                    .put("offset", offset)
                    .put("written", count),
            )
        } catch (t: Throwable) {
            ApiOutcome.fail(
                BridgeErrorKind.INTERNAL,
                "write failed: ${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    /** Writes every entry into the session; null on success, a failure outcome otherwise. */
    private fun writeEntries(
        call: ApiCall,
        sessionId: Int,
        sources: List<File>,
    ): ApiOutcome? =
        try {
            val installer = call.context.packageManager.packageInstaller
            installer.openSession(sessionId).use { session ->
                for (file in sources) {
                    if (file.length() > MAX_APK_BYTES) {
                        return ApiOutcome.fail(
                            BridgeErrorKind.INVALID_ARGS,
                            "${file.name} is larger than 512 MiB",
                        )
                    }

                    writeEntry(session, file)
                }
            }

            null
        } catch (t: Throwable) {
            ApiOutcome.fail(
                BridgeErrorKind.INTERNAL,
                "writing the session failed: ${t.javaClass.simpleName}: ${t.message}",
            )
        }

    /** Streams one APK into its session slot. */
    private fun writeEntry(
        session: android.content.pm.PackageInstaller.Session,
        file: File,
    ) {
        file.inputStream().use { input ->
            session.openWrite(file.name, 0, file.length()).use { output ->
                input.copyTo(output)
                session.fsync(output)
            }
        }
    }

    /** `commit`: hand the session to the platform and report how it ended up waiting. */
    private fun commit(call: ApiCall): ApiOutcome {
        val sessionId =
            call.args["sessionId"]?.trim()?.toIntOrNull()
                ?: return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "sessionId is required")

        return commitSession(call, sessionId, JSONObject().put("sessionId", sessionId))
    }

    private fun commitSession(
        call: ApiCall,
        sessionId: Int,
        summary: JSONObject,
    ): ApiOutcome {
        val context = call.context

        return try {
            val flags =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
            val session =
                runCatching {
                    context.packageManager.packageInstaller.getSessionInfo(sessionId)
                }.getOrNull()
            val packageName =
                summary.optString("package").ifEmpty {
                    session?.appPackageName.orEmpty()
                }
            val label = summary.optString("label").ifEmpty { packageName }

            val pending =
                PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, InstallResultReceiver::class.java)
                        .putExtra(InstallResultReceiver.EXTRA_SESSION, sessionId)
                        .putExtra(InstallResultReceiver.EXTRA_PACKAGE, packageName)
                        .putExtra(InstallResultReceiver.EXTRA_LABEL, label),
                    flags,
                )

            context.packageManager.packageInstaller
                .openSession(sessionId)
                .use { it.commit(pending.intentSender) }

            ApiOutcome.ok(
                summary
                    .put("result", "pending_user")
                    .put("sessionId", sessionId)
                    .put(
                        "detail",
                        "the platform takes it from here; the outcome arrives as a " +
                            "package_install broadcast and is reported by action=sessions",
                    ),
            )
        } catch (t: Throwable) {
            ApiOutcome.fail(
                BridgeErrorKind.INTERNAL,
                "commit failed: ${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    /** `abandon`: drop a session that will not be committed. */
    private fun abandon(call: ApiCall): ApiOutcome {
        val sessionId =
            call.args["sessionId"]?.trim()?.toIntOrNull()
                ?: return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "sessionId is required")

        return try {
            call.context.packageManager.packageInstaller
                .abandonSession(sessionId)

            ApiOutcome.ok(JSONObject().put("result", "abandoned").put("sessionId", sessionId))
        } catch (t: Throwable) {
            ApiOutcome.fail(
                BridgeErrorKind.INTERNAL,
                "abandon failed: ${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    /** `sessions`: this app's live sessions plus the last outcome the receiver saw. */
    private fun sessions(call: ApiCall): ApiOutcome {
        val installer = call.context.packageManager.packageInstaller
        val array = JSONArray()

        // `mySessions` can throw when the installer service is unavailable; a list of
        // sessions that cannot be read is not the same as no sessions.
        val live = runCatching { installer.mySessions.toList() }
        for (session in live.getOrDefault(emptyList())) {
            array.put(
                JSONObject()
                    .put("sessionId", session.sessionId)
                    .put("progress", session.progress)
                    .put("active", session.isActive)
                    .put("sealed", session.isSealed),
            )
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "sessions")
                .put("sessions", array)
                .put("count", array.length())
                .put(
                    "listError",
                    live.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                        ?: JSONObject.NULL,
                ).put("lastResult", InstallResultReceiver.lastResult() ?: JSONObject.NULL),
        )
    }

    private fun parse(
        context: Context,
        file: File,
    ): android.content.pm.PackageInfo? =
        runCatching {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull()

    /** SHA-256 of each signing certificate, as lowercase hex, in the platform's order. */
    private fun signerDigests(info: android.content.pm.PackageInfo): List<String> {
        val signatures =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                info.signatures
            }

        return signatures.orEmpty().map { signature ->
            MessageDigest
                .getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }

    /** The archive's label, which needs its own paths set before it can be resolved. */
    private fun labelOf(
        pm: android.content.pm.PackageManager,
        archive: android.content.pm.PackageInfo,
        base: File,
    ): String {
        val app = archive.applicationInfo ?: return archive.packageName
        app.sourceDir = base.path
        app.publicSourceDir = base.path

        return runCatching { pm.getApplicationLabel(app).toString() }
            .getOrDefault(archive.packageName)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")

        file.inputStream().use { input ->
            val buffer = ByteArray(DIGEST_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }

        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyBounded(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        count: Long,
    ) {
        val buffer = ByteArray(DIGEST_BUFFER)
        var remaining = count

        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    /** Skips exactly [count] bytes, or fails: `InputStream.skip` may skip fewer. */
    private fun skipFully(
        input: java.io.InputStream,
        count: Long,
    ) {
        var remaining = count

        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped

                continue
            }
            // A stream that skips nothing but still has bytes only moves via read.
            if (input.read() < 0) throw java.io.EOFException("wanted $count bytes to skip")
            remaining--
        }
    }

    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
}

/**
 * Releases a session that will not be committed, best-effort.
 *
 * A session left open holds the size it reserved for as long as the package manager
 * keeps it, which on a device already short of space is the failure that follows the
 * first one. If the abandon itself fails there is nothing else to do.
 */
private fun abandonQuietly(
    context: Context,
    sessionId: Int,
) {
    runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
}

/**
 * `setInstallLocation` takes the platform's install-location constants, which are hidden
 * API; these are their values (`PackageHelper.INSTALL_LOCATION_*`).
 */
private fun installLocation(value: String?): Int? =
    when (value?.trim()?.lowercase()) {
        "auto" -> INSTALL_LOCATION_AUTO
        "internal" -> INSTALL_LOCATION_INTERNAL_ONLY
        "external", "preferexternal" -> INSTALL_LOCATION_PREFER_EXTERNAL
        else -> null
    }

private const val INSTALL_LOCATION_AUTO = 0
private const val INSTALL_LOCATION_INTERNAL_ONLY = 1
private const val INSTALL_LOCATION_PREFER_EXTERNAL = 2
