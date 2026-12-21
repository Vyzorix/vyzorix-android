package com.vyzorix.screens

import android.content.Intent
import android.net.Uri

/**
 * One typed extra on a launch intent.
 *
 * The type is explicit because `am` needs a different flag per type and a silent
 * coercion would hand the target activity a value it cannot read. The wire
 * vocabulary is the contract's: `string|int|long|float|bool|uri`.
 */
data class IntentExtra(
    val key: String,
    val type: Type,
    val value: String,
) {
    enum class Type(
        val wire: String,
    ) {
        STRING("string"),
        INT("int"),
        LONG("long"),
        FLOAT("float"),
        BOOL("bool"),
        URI("uri"),
        ;

        companion object {
            fun fromWire(wire: String): Type? = entries.firstOrNull { it.wire == wire.lowercase() }
        }
    }
}

/**
 * The intent-shaped part of a launch: everything except the target component.
 *
 * A launcher surface launches components. It does not broadcast into the system,
 * so an action or data without a component is refused by the API layer rather than
 * being turned into an implicit intent here.
 */
data class LaunchIntent(
    val action: String? = null,
    val categories: List<String> = emptyList(),
    val data: String? = null,
    val extras: List<IntentExtra> = emptyList(),
    val flags: Int = 0,
) {
    val isEmpty: Boolean
        get() =
            action == null &&
                categories.isEmpty() &&
                data == null &&
                extras.isEmpty() &&
                flags == 0

    /** The `am start-activity` arguments that carry this intent, component excluded. */
    fun amArgs(): List<String> =
        buildList {
            action?.let {
                add("-a")
                add(it)
            }
            for (category in categories) {
                add("-c")
                add(category)
            }
            data?.let {
                add("-d")
                add(it)
            }
            if (flags != 0) {
                add("-f")
                add(flags.toString())
            }
            for (extra in extras) {
                add(extra.type.amFlag())
                add(extra.key)
                add(extra.value)
            }
        }

    /** Applies this intent to an [Intent], for the tier-1 notification path. */
    fun applyTo(intent: Intent) {
        action?.let { intent.action = it }
        for (category in categories) intent.addCategory(category)
        data?.let { intent.data = Uri.parse(it) }
        if (flags != 0) intent.addFlags(flags)
        for (extra in extras) {
            when (extra.type) {
                IntentExtra.Type.STRING -> intent.putExtra(extra.key, extra.value)
                IntentExtra.Type.INT -> intent.putExtra(extra.key, extra.value.toInt())
                IntentExtra.Type.LONG -> intent.putExtra(extra.key, extra.value.toLong())
                IntentExtra.Type.FLOAT -> intent.putExtra(extra.key, extra.value.toFloat())
                IntentExtra.Type.BOOL -> intent.putExtra(extra.key, extra.value.toBoolean())
                IntentExtra.Type.URI -> intent.putExtra(extra.key, Uri.parse(extra.value))
            }
        }
    }

    private fun IntentExtra.Type.amFlag(): String =
        when (this) {
            IntentExtra.Type.STRING -> "--es"
            IntentExtra.Type.INT -> "--ei"
            IntentExtra.Type.LONG -> "--el"
            IntentExtra.Type.FLOAT -> "--ef"
            IntentExtra.Type.BOOL -> "--ez"
            IntentExtra.Type.URI -> "--eu"
        }
}
