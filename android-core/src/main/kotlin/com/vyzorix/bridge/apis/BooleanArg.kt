package com.vyzorix.bridge.apis

/**
 * A boolean argument as the console writes it.
 *
 * The bridge carries arguments as strings, and a console sends `1` as readily as
 * `true`; `"1".toBooleanStrictOrNull()` is null, which silently turned `icons=1` into
 * "no icons" on a live device. Both spellings are accepted here, and anything else
 * falls back to the documented default rather than to a silent `false`.
 */
internal fun booleanArg(
    value: String?,
    default: Boolean,
): Boolean =
    when (value?.trim()?.lowercase()) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> default
    }
