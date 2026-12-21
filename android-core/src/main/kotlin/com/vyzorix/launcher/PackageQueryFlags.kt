package com.vyzorix.launcher

import android.content.pm.PackageManager

/**
 * The `PackageManager` flags that make a disabled component visible.
 *
 * Activity Launcher passes both flags on every query, and without them a disabled
 * package or activity simply does not exist as far as a launcher is concerned —
 * which is the opposite of what a user needs when the question is "why will
 * this not start". `MATCH_DISABLED_UNTIL_USED_COMPONENTS` is API 24; the module's
 * `minSdk` is 26, so neither flag needs a version guard.
 */
object PackageQueryFlags {
    const val DISABLED: Int =
        PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS

    /** Flags for a package query. */
    fun packages(includeDisabled: Boolean): Int = if (includeDisabled) DISABLED else 0

    /** Flags for a package query that also wants its activities. */
    fun activities(includeDisabled: Boolean): Int =
        PackageManager.GET_ACTIVITIES or packages(includeDisabled)
}
