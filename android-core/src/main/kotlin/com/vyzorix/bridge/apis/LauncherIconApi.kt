package com.vyzorix.bridge.apis

import android.content.pm.PackageManager
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.launcher.LauncherIconStore
import com.vyzorix.launcher.versionCodeOf
import org.json.JSONObject

/**
 * One package's or activity's icon, encoded, hashed and ready to render.
 *
 * The console never blocks a row on this: a monogram paints first and the image
 * replaces it when it arrives. The hash is the cache key on both sides, so a changed
 * icon invalidates without a version column. A package that ships no icon answers
 * [ICON_UNAVAILABLE] — a normal answer, not an error, because the monogram is a
 * perfectly good row.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object LauncherIconApi : ApiHandler {
    const val NAME = "launcher_icon"

    const val ICON_UNAVAILABLE = "icon_unavailable"
    const val NO_SUCH_PACKAGE = "no_such_package"

    override fun handle(call: ApiCall): ApiOutcome {
        val packageName = call.args["package"]?.trim().orEmpty()
        if (packageName.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "package is required")
        }

        val sizeArg = call.args["size"]?.trim()
        val size =
            if (sizeArg.isNullOrEmpty()) {
                LauncherIconStore.DEFAULT_SIZE
            } else {
                sizeArg.toIntOrNull()
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "size must be an integer between 24 and 256",
                    )
            }
        val format =
            call.args["format"]
                ?.trim()
                ?.lowercase()
                .orEmpty()
                .ifEmpty { LauncherIconStore.PNG }
        if (format != LauncherIconStore.PNG && format != LauncherIconStore.WEBP) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "format must be png or webp")
        }

        val pm = call.context.packageManager
        val info =
            try {
                pm.getPackageInfo(packageName, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                return ApiOutcome.fail(
                    NO_SUCH_PACKAGE,
                    "no package named $packageName (${e.message})",
                )
            }

        val requested = call.args["activity"]?.trim().orEmpty()
        val activity =
            if (requested.isEmpty()) {
                null
            } else {
                normalizeComponent(packageName, requested).substringAfter('/')
            }

        val icon =
            LauncherIconStore.encode(
                pm = pm,
                packageName = packageName,
                versionCode = versionCodeOf(info),
                activity = activity,
                size = size,
                format = format,
            )
                ?: return ApiOutcome.fail(
                    ICON_UNAVAILABLE,
                    "$packageName ships no icon for ${activity ?: "its application"}",
                )

        return ApiOutcome.ok(
            JSONObject()
                .put("package", packageName)
                .apply { activity?.let { put("activity", it) } }
                .put("hash", icon.hash)
                .put("mime", icon.mime)
                .put("width", icon.width)
                .put("height", icon.height)
                .put("bytes", icon.bytes.size)
                .put("data", icon.base64)
                .put("source", icon.source)
                .put("format", format),
        )
    }
}
