package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall

/**
 * The argument handling every action-style API shares.
 *
 * The bridge carries arguments as strings, and each handler used to repeat the same
 * three lines to read one. Worse, each one decided *differently* what an unknown action
 * means. These helpers make the answer uniform: an unknown action is refused with the
 * list of valid ones, and a numeric argument that is not a number falls back to the
 * documented default rather than to zero.
 */
internal object Args {
    /** The requested action, or null when it is not one of [allowed]. */
    fun action(
        call: ApiCall,
        allowed: List<String>,
        default: String,
    ): String? {
        val requested =
            call.args["action"]
                ?.trim()
                ?.lowercase()
                .orEmpty()

        if (requested.isEmpty()) return default
        if (requested in allowed) return requested

        return null
    }

    fun text(
        call: ApiCall,
        key: String,
        default: String = "",
    ): String = call.args[key]?.trim().takeUnless { it.isNullOrEmpty() } ?: default

    fun long(
        call: ApiCall,
        key: String,
        default: Long,
    ): Long = call.args[key]?.trim()?.toLongOrNull() ?: default

    fun int(
        call: ApiCall,
        key: String,
        default: Int,
    ): Int = call.args[key]?.trim()?.toIntOrNull() ?: default

    fun bool(
        call: ApiCall,
        key: String,
        default: Boolean,
    ): Boolean = booleanArg(call.args[key], default)

    /** A comma-separated list, trimmed, with empty entries dropped. */
    fun csv(
        call: ApiCall,
        key: String,
    ): List<String> =
        call.args[key]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

    fun unknownAction(
        action: String?,
        allowed: List<String>,
    ) = com.vyzorix.bridge.ApiOutcome.fail(
        com.vyzorix.bridge.BridgeErrorKind.INVALID_ARGS,
        "unknown action $action; expected ${allowed.joinToString("|")}",
    )
}
