package com.vyzorix.screens

/** One virtual screen's lifecycle state, as the console sees it. */
enum class ScreenState(
    val wire: String,
) {
    CREATING("creating"),
    LIVE("live"),
    CLOSING("closing"),
    DEAD("dead"),
}

/** One virtual screen. Immutable: a change is a new value in the registry. */
data class Screen(
    val screenId: String,
    val displayId: Int,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val tier: Int,
    val mechanism: String,
    val packageName: String,
    val activity: String,
    val state: ScreenState,
    val createdAt: Long,
    val codec: String,
)

/**
 * Refusal codes shared with the console's failure table.
 *
 * They are strings, not an enum, because they cross the bridge as JSON and the
 * console matches them literally. Keeping them here means the device cannot drift
 * from the contract's table without a compile error at the use site.
 */
object ScreenErrors {
    const val TIER_REQUIRED = "tier_required"
    const val SCREENS_UNAVAILABLE = "screens_unavailable"
    const val SCREEN_LIMIT = "screen_limit"
    const val NO_SUCH_SCREEN = "no_such_screen"
    const val DISPLAY_UNAVAILABLE = "display_unavailable"
    const val NO_LAUNCHER_ACTIVITY = "no_launcher_activity"
    const val IMPLICIT_INTENT_REFUSED = "implicit_intent_refused"
    const val NOT_EXPORTED = "not_exported"
    const val COMPONENT_DISABLED = "component_disabled"
    const val PERMISSION_DENIED = "permission_denied"
    const val LAUNCH_FAILED = "launch_failed"
    const val INVALID_ARGS = "invalid_args"
    const val INTERNAL = "internal"
}

/** A refusal with a code the console can render. */
class ScreenException(
    val code: String,
    override val message: String,
) : Exception(message)
