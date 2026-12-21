package com.vyzorix.launcher

import android.content.pm.PackageManager
import android.content.res.Configuration
import java.util.Locale

/**
 * An application's label in a locale the caller asked for.
 *
 * `loadLabel` answers in the *system* locale, which is the wrong language whenever
 * the user reads a different one. Activity Launcher resolves the package's own
 * resources under a requested configuration; this does the same, best effort: any
 * failure (no resources, no label resource, an unparseable tag) returns null and
 * the caller keeps the system label rather than surfacing an error.
 */
object LocalisedLabel {
    /**
     * Serialises the mutation of a package's `Resources` configuration.
     *
     * `updateConfiguration` changes a cached `Resources` instance shared by every
     * caller of `getResourcesForApplication`, so two dispatch threads resolving
     * different locales would read each other's configuration. The lock keeps the
     * swap-and-restore atomic.
     */
    private val lock = Any()

    fun resolve(
        pm: PackageManager,
        packageName: String,
        labelRes: Int,
        locale: String?,
    ): String? {
        val tag = locale?.trim().orEmpty()
        if (labelRes == 0 || tag.isEmpty()) return null

        val language = Locale.forLanguageTag(tag)
        if (language.language.isEmpty()) return null

        return synchronized(lock) {
            runCatching {
                val resources = pm.getResourcesForApplication(packageName)
                val previous = Configuration(resources.configuration)
                val requested = Configuration(previous)
                requested.setLocale(language)
                @Suppress("DEPRECATION")
                resources.updateConfiguration(requested, resources.displayMetrics)
                try {
                    resources.getString(labelRes)
                } finally {
                    @Suppress("DEPRECATION")
                    resources.updateConfiguration(previous, resources.displayMetrics)
                }
            }.getOrNull()
        }
    }
}
