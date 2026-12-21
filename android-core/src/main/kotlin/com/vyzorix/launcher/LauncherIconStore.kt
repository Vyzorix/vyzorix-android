package com.vyzorix.launcher

import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** One encoded icon, ready to cross the bridge. */
data class EncodedIcon(
    val hash: String,
    val mime: String,
    val width: Int,
    val height: Int,
    val bytes: ByteArray,
    val source: String,
) {
    val base64: String get() = Base64.encodeToString(bytes, Base64.NO_WRAP)
}

/**
 * Renders a package or activity icon to PNG/WebP, hashes it, and keeps the last few
 * in memory.
 *
 * ## Why the hash is the cache key
 *
 * The console keys its own cache by `hash`, so a package that changes its icon
 * invalidates every client without a version column anywhere: the bytes changed,
 * therefore the hash changed, therefore the old entry is unreachable. That is why
 * `launcher_apps?icons=1` returns a hash computed exactly the way `launcher_icon`
 * computes it — same size, same format — so the console can skip a request for an
 * icon it already holds.
 *
 * ## Bounds
 *
 * `size` is clamped to 24..256 and the encoded payload is kept under 256 KiB by
 * stepping the bitmap down. Some packages ship no icon at all; that is a normal
 * answer ([encode] returns null), not an error.
 */
object LauncherIconStore {
    const val MIN_SIZE = 24
    const val MAX_SIZE = 256
    const val DEFAULT_SIZE = 96
    const val MAX_BYTES = 256 * 1024

    const val PNG = "png"
    const val WEBP = "webp"

    const val SOURCE_ACTIVITY = "activity"
    const val SOURCE_APPLICATION = "application"
    const val SOURCE_ADAPTIVE = "adaptive"
    const val SOURCE_FALLBACK = "fallback"

    private const val LRU_CAPACITY = 200

    /** Access-ordered, so the first entry in an iteration is the least recently used. */
    private val cache = LinkedHashMap<String, EncodedIcon>(64, 0.75f, true)

    /** Clamps a requested size into the supported range. */
    fun clampSize(size: Int): Int = size.coerceIn(MIN_SIZE, MAX_SIZE)

    /**
     * Encodes the icon for [packageName], or null when it ships none.
     *
     * [activity] selects the activity's own icon when it declares one; the package
     * icon is used when no activity is named, and as the fallback when the named
     * activity declares none.
     */
    fun encode(
        pm: PackageManager,
        packageName: String,
        versionCode: Long,
        activity: String?,
        size: Int,
        format: String,
    ): EncodedIcon? {
        val clamped = clampSize(size)
        val key = "$packageName|$versionCode|${activity.orEmpty()}|$clamped|$format"

        synchronized(cache) {
            cache[key]?.let { return it }
        }

        val resolved = resolveDrawable(pm, packageName, activity) ?: return null
        val encoded = render(resolved.first, clamped, format, resolved.second) ?: return null

        synchronized(cache) {
            cache[key] = encoded
            while (cache.size > LRU_CAPACITY) {
                cache.remove(cache.keys.first())
            }
        }

        return encoded
    }

    /**
     * The hash of a package's application icon at the default size and format.
     *
     * Used by `launcher_apps?icons=1` so a row carries the same hash a default
     * `launcher_icon` call would return.
     */
    fun hashOf(
        pm: PackageManager,
        packageName: String,
        versionCode: Long,
    ): String? = encode(pm, packageName, versionCode, null, DEFAULT_SIZE, PNG)?.hash

    private fun resolveDrawable(
        pm: PackageManager,
        packageName: String,
        activity: String?,
    ): Pair<Drawable, String>? {
        if (!activity.isNullOrEmpty()) {
            val info =
                runCatching {
                    pm.getActivityInfo(ComponentName(packageName, activity), 0)
                }.getOrNull()
            if (info != null) {
                if (info.icon != 0) {
                    val drawable = runCatching { info.loadIcon(pm) }.getOrNull()
                    if (drawable != null) return drawable to sourceOf(drawable, SOURCE_ACTIVITY)
                }
                val application = applicationIcon(pm, packageName)
                if (application != null) {
                    return application to sourceOf(application, SOURCE_FALLBACK)
                }
            }

            return null
        }

        val application = applicationIcon(pm, packageName) ?: return null

        return application to sourceOf(application, SOURCE_APPLICATION)
    }

    private fun applicationIcon(
        pm: PackageManager,
        packageName: String,
    ): Drawable? {
        val info = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull() ?: return null
        if (info.icon == 0) return null

        return runCatching { info.loadIcon(pm) }.getOrNull()
    }

    private fun sourceOf(
        drawable: Drawable,
        origin: String,
    ): String = if (drawable is AdaptiveIconDrawable) SOURCE_ADAPTIVE else origin

    private fun render(
        drawable: Drawable,
        size: Int,
        format: String,
        source: String,
    ): EncodedIcon? {
        var current = size
        while (current >= MIN_SIZE) {
            val bytes = rasterise(drawable, current, format) ?: return null
            if (bytes.size <= MAX_BYTES) {
                return EncodedIcon(
                    hash = hashOf(bytes),
                    mime = if (format == WEBP) "image/webp" else "image/png",
                    width = current,
                    height = current,
                    bytes = bytes,
                    source = source,
                )
            }
            current /= 2
        }

        return null
    }

    private fun rasterise(
        drawable: Drawable,
        size: Int,
        format: String,
    ): ByteArray? =
        runCatching {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)

            val out = ByteArrayOutputStream()
            bitmap.compress(compressFormat(format), 100, out)
            bitmap.recycle()

            out.toByteArray()
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun compressFormat(format: String): Bitmap.CompressFormat =
        if (format == WEBP) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSLESS
            } else {
                Bitmap.CompressFormat.WEBP
            }
        } else {
            Bitmap.CompressFormat.PNG
        }

    /** The first 16 hex characters of SHA-256 over [bytes]. */
    fun hashOf(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
            .take(16)
}
