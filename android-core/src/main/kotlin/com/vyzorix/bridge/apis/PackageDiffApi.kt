package com.vyzorix.bridge.apis

import android.content.Context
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
 * What changed in the package table between two points in time.
 *
 * A snapshot is the package name, version code, signing certificate digest, installer and
 * the flags that say whether the package is hidden or disabled. Diffing two of them
 * answers the questions that matter after an incident or an OTA: what appeared, what
 * vanished, what changed version, and what changed signer — the one that means "this is
 * not the app it was".
 *
 * `action=diff` compares the two newest snapshots, or `from=<snapshot>` against a named
 * baseline, which is what a caller pinning a known-good state wants. `action=prune` keeps
 * a chosen number. A package that is merely hidden is not reported as removed: the
 * snapshot keeps the flag.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object PackageDiffApi : ApiHandler {
    const val NAME = "package_diff"

    private val ACTIONS = listOf("snapshot", "diff", "list", "prune")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "snapshot")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)
        val context = call.context

        return when (action) {
            "snapshot" -> ApiOutcome.ok(snapshot(context))
            "diff" -> diff(context, Args.text(call, "from"))
            "list" ->
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "list")
                        .put("snapshots", JSONArray(snapshots(context).map { it.name })),
                )
            else -> {
                val keep = Args.int(call, "keep", MAX_SNAPSHOTS).coerceIn(1, MAX_SNAPSHOTS)

                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "pruned")
                        .put("removed", pruneTo(context, keep))
                        .put("kept", snapshots(context).size),
                )
            }
        }
    }

    private fun snapshot(context: Context): JSONObject {
        val entries = JSONObject()

        for ((name, info) in list(context)) {
            entries.put(name, info)
        }

        val file = File(dir(context), snapshotName())
        file.writeText(entries.toString())
        pruneTo(context, MAX_SNAPSHOTS)

        return JSONObject()
            .put("result", "snapshot")
            .put("snapshot", file.name)
            .put("packages", entries.length())
    }

    private fun diff(
        context: Context,
        from: String,
    ): ApiOutcome {
        val files = snapshots(context)
        if (files.size < 2) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "insufficient")
                    .put("detail", "two snapshots are needed; take another with action=snapshot"),
            )
        }

        // A named baseline compares against a known-good state rather than whatever
        // happened to be taken before last. A name that is not there is a refusal, not a
        // reason to silently compare against a different pair.
        val baseline =
            if (from.isEmpty()) {
                files[files.size - 2]
            } else {
                files.firstOrNull { it.name == from }
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "no snapshot named $from; have ${files.joinToString(",") { it.name }}",
                    )
            }

        if (baseline.name == files.last().name) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "same_snapshot")
                    .put("detail", "$from is the newest snapshot; take another first"),
            )
        }

        val previous =
            runCatching { JSONObject(baseline.readText()) }.getOrNull()
                ?: return ApiOutcome.fail(BridgeErrorKind.INTERNAL, "the baseline is unreadable")
        val current =
            runCatching { JSONObject(files.last().readText()) }.getOrNull()
                ?: return ApiOutcome.fail(
                    BridgeErrorKind.INTERNAL,
                    "the latest snapshot is unreadable",
                )

        val added = JSONArray()
        val removed = JSONArray()
        val changed = JSONArray()
        var signerChanges = false

        for (name in current.keys()) {
            val now = current.optJSONObject(name) ?: continue
            val before = previous.optJSONObject(name)

            if (before == null) {
                added.put(name)

                continue
            }

            val fields = JSONArray()
            for (field in COMPARED) {
                if (before.optString(field) != now.optString(field)) {
                    if (field == "signer") signerChanges = true
                    fields.put(
                        JSONObject()
                            .put("field", field)
                            .put("from", before.optString(field))
                            .put("to", now.optString(field)),
                    )
                }
            }
            if (fields.length() > 0) {
                changed.put(JSONObject().put("package", name).put("changes", fields))
            }
        }

        for (name in previous.keys()) {
            if (!current.has(name)) removed.put(name)
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "diff")
                .put("from", baseline.name)
                .put("to", files.last().name)
                .put("added", added)
                .put("removed", removed)
                .put("changed", changed)
                .put("signerChanges", signerChanges),
        )
    }

    private fun list(context: Context): List<Pair<String, JSONObject>> {
        val pm = context.packageManager
        val flags =
            PackageManager.MATCH_UNINSTALLED_PACKAGES or
                PackageManager.MATCH_DISABLED_COMPONENTS
        val packages = runCatching { pm.getInstalledPackages(flags) }.getOrDefault(emptyList())

        return packages.map { info ->
            info.packageName to
                JSONObject()
                    .put("versionCode", versionCodeOf(info).toString())
                    .put("signer", signerDigest(info))
                    .put("installer", installerOf(pm, info.packageName))
                    .put("enabled", (info.applicationInfo?.enabled ?: false).toString())
                    .put("system", ((info.applicationInfo?.flags ?: 0) and 1 != 0).toString())
        }
    }

    private fun dir(context: Context): File = File(context.filesDir, "pkg").apply { mkdirs() }

    /**
     * A snapshot file name that sorts by time and cannot collide.
     *
     * Two snapshots taken in the same millisecond used to write the same name, so the
     * second silently replaced the first and `diff` compared a snapshot with itself.
     */
    private fun snapshotName(): String {
        val suffix = System.nanoTime().toString().takeLast(NAME_SUFFIX_DIGITS)

        return "${System.currentTimeMillis()}-$suffix.json"
    }

    /**
     * Who installed [packageName], or "" when the platform will not say.
     *
     * `getInstallSourceInfo` is API 30; before that the deprecated call is the answer.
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

    private fun snapshots(context: Context): List<File> =
        runCatching { dir(context).listFiles()?.sortedBy { it.name }.orEmpty() }
            .getOrDefault(emptyList())

    private fun pruneTo(
        context: Context,
        keep: Int,
    ): Int {
        var removed = 0

        while (snapshots(context).size > keep) {
            if (!snapshots(context).first().delete()) break
            removed++
        }

        return removed
    }

    private fun signerDigest(info: android.content.pm.PackageInfo): String {
        val signatures =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                info.signatures
            }
        val first = signatures?.firstOrNull() ?: return ""

        return MessageDigest
            .getInstance("SHA-256")
            .digest(first.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private const val MAX_SNAPSHOTS = 5

    /** Digits of `nanoTime` appended to a name, so two snapshots in one millisecond differ. */
    private const val NAME_SUFFIX_DIGITS = 6

    private val COMPARED = listOf("versionCode", "signer", "installer", "enabled", "system")
}
