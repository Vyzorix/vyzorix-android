package com.vyzorix.bridge.apis

import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.screens.IntentExtra
import com.vyzorix.screens.LaunchIntent
import com.vyzorix.screens.ScreenErrors
import org.json.JSONArray
import org.json.JSONObject

/** The outcome of reading the intent-shaped arguments of a launch. */
internal sealed interface ParsedLaunch {
    data class Ok(
        val intent: LaunchIntent,
    ) : ParsedLaunch

    data class Invalid(
        val code: String,
        val detail: String,
    ) : ParsedLaunch
}

/**
 * Reads `action`, `categories`, `data`, `extras` and `flags` off a bridge call.
 *
 * Bridge arguments are flat strings, so a structured argument arrives JSON-encoded
 * in one string. That is the transport's shape, not a contract change: `extras` is
 * `{"key": {"type": "int", "value": "42"}}` exactly as the contract writes it.
 *
 * Every failure is `INVALID_ARGS` except an intent with no component, which is
 * `IMPLICIT_INTENT_REFUSED`: this surface launches components, it does not
 * broadcast into the system.
 */
internal object LaunchArgs {
    fun parse(args: Map<String, String>): ParsedLaunch {
        val action = args["action"]?.trim()?.takeIf { it.isNotEmpty() }
        val data = args["data"]?.trim()?.takeIf { it.isNotEmpty() }

        val categories =
            when (val parsed = parseList(args["categories"])) {
                is ListResult.Ok -> parsed.values
                is ListResult.Invalid -> return ParsedLaunch.Invalid(
                    BridgeErrorKind.INVALID_ARGS,
                    "categories: ${parsed.detail}",
                )
            }

        val flags =
            when (val parsed = parseFlags(args["flags"])) {
                is FlagResult.Ok -> parsed.value
                is FlagResult.Invalid -> return ParsedLaunch.Invalid(
                    BridgeErrorKind.INVALID_ARGS,
                    "flags: ${parsed.detail}",
                )
            }

        val extras =
            when (val parsed = parseExtras(args["extras"])) {
                is ExtraResult.Ok -> parsed.values
                is ExtraResult.Invalid -> return ParsedLaunch.Invalid(
                    BridgeErrorKind.INVALID_ARGS,
                    parsed.detail,
                )
            }

        return ParsedLaunch.Ok(
            LaunchIntent(
                action = action,
                categories = categories,
                data = data,
                extras = extras,
                flags = flags,
            ),
        )
    }

    /** The refusal an intent with no target component earns. */
    fun implicitRefusal(): ParsedLaunch.Invalid =
        ParsedLaunch.Invalid(
            ScreenErrors.IMPLICIT_INTENT_REFUSED,
            "an action, category or data needs a package or activity target",
        )

    private sealed interface ListResult {
        data class Ok(
            val values: List<String>,
        ) : ListResult

        data class Invalid(
            val detail: String,
        ) : ListResult
    }

    private fun parseList(raw: String?): ListResult {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return ListResult.Ok(emptyList())

        val items =
            if (value.startsWith("[")) {
                runCatching { JSONArray(value) }.getOrNull()
                    ?: return ListResult.Invalid("must be a JSON array of strings")
            } else {
                return ListResult.Ok(value.split(',').map { it.trim() }.filter { it.isNotEmpty() })
            }

        return ListResult.Ok(
            buildList {
                for (index in 0 until items.length()) {
                    val item = items.optString(index).trim()
                    if (item.isNotEmpty()) add(item)
                }
            },
        )
    }

    private sealed interface FlagResult {
        data class Ok(
            val value: Int,
        ) : FlagResult

        data class Invalid(
            val detail: String,
        ) : FlagResult
    }

    private fun parseFlags(raw: String?): FlagResult {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return FlagResult.Ok(0)

        val tokens =
            if (value.startsWith("[")) {
                val items =
                    runCatching { JSONArray(value) }.getOrNull()
                        ?: return FlagResult.Invalid("must be a JSON array of integers")
                (0 until items.length()).map { items.optString(it) }
            } else {
                value.split(',')
            }

        var flags = 0
        for (token in tokens) {
            val parsed =
                parseInt(token.trim())
                    ?: return FlagResult.Invalid("'$token' is not an integer")

            flags = flags or parsed
        }

        return FlagResult.Ok(flags)
    }

    private sealed interface ExtraResult {
        data class Ok(
            val values: List<IntentExtra>,
        ) : ExtraResult

        data class Invalid(
            val detail: String,
        ) : ExtraResult
    }

    private fun parseExtras(raw: String?): ExtraResult {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return ExtraResult.Ok(emptyList())

        val object0 =
            runCatching { JSONObject(value) }.getOrNull()
                ?: return ExtraResult.Invalid("extras must be a JSON object of typed values")

        val extras = mutableListOf<IntentExtra>()
        val keys = object0.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.isBlank()) return ExtraResult.Invalid("an extra key must not be blank")

            val spec =
                object0.optJSONObject(key)
                    ?: return ExtraResult.Invalid(
                        "extra '$key' must be {\"type\": ..., \"value\": ...}",
                    )
            val typeWire = spec.optString("type").trim()
            val type =
                IntentExtra.Type.fromWire(typeWire)
                    ?: return ExtraResult.Invalid(
                        "extra '$key' has unknown type '$typeWire'",
                    )
            val rawValue = spec.opt("value")?.toString() ?: ""

            val valid =
                when (type) {
                    IntentExtra.Type.INT -> parseInt(rawValue) != null
                    IntentExtra.Type.LONG -> rawValue.toLongOrNull() != null
                    IntentExtra.Type.FLOAT -> rawValue.toFloatOrNull() != null
                    IntentExtra.Type.BOOL -> rawValue.toBooleanStrictOrNull() != null
                    IntentExtra.Type.STRING, IntentExtra.Type.URI -> true
                }
            if (!valid) {
                return ExtraResult.Invalid("extra '$key' is not a valid ${type.wire}")
            }

            extras += IntentExtra(key = key, type = type, value = rawValue)
        }

        return ExtraResult.Ok(extras)
    }

    /** A decimal integer, or `0x`-prefixed hex — the two ways an intent flag is written. */
    private fun parseInt(token: String): Int? =
        if (token.startsWith("0x", ignoreCase = true)) {
            token.substring(2).toIntOrNull(16)
        } else {
            token.toIntOrNull()
        }
}
