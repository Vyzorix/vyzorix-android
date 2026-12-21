package com.vyzorix.launcher

/**
 * Recents and favourites, bounded and keyed by `(package, activity)`.
 *
 * Both are device facts: they follow the user between browsers, and the console
 * keeps only a mirror. One row per component means a launch of the same activity
 * twice refreshes `at` and increments `count` rather than growing the list, which is
 * what makes a bounded table honest rather than lossy.
 */
object LauncherHistory {
    const val MAX_RECENTS = 32
    const val MAX_FAVOURITES = 64

    /** Written on a successful launch only; a failure never enters the list. */
    fun record(
        inventory: LauncherInventory,
        packageName: String,
        activity: String?,
        label: String,
        at: Long,
    ) {
        inventory.store().recordRecent(
            packageName = packageName,
            activity = activity.orEmpty(),
            label = label,
            at = at,
            limit = MAX_RECENTS,
        )
    }

    fun recents(inventory: LauncherInventory): List<HistoryEntry> =
        inventory.store().recents(MAX_RECENTS)

    fun clearRecents(inventory: LauncherInventory) {
        inventory.store().clearRecents()
    }

    fun setFavourite(
        inventory: LauncherInventory,
        packageName: String,
        activity: String?,
        label: String,
        favourite: Boolean,
        at: Long,
    ) {
        inventory.store().setFavourite(
            packageName = packageName,
            activity = activity.orEmpty(),
            label = label,
            favourite = favourite,
            at = at,
            limit = MAX_FAVOURITES,
        )
    }

    fun favourites(inventory: LauncherInventory): List<HistoryEntry> =
        inventory.store().favourites(MAX_FAVOURITES)
}
