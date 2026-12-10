// The literals below are wire data (regex tables and JSON payloads). Splitting
// them would make them harder to check against the format they encode.
@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.command

import java.io.File
import kotlin.math.ln
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Redacts app text before it leaves the device.
 *
 * The supervisor returns raw logs, event detail and env values. The console must
 * never see a secret, so this runs on the device, after the supervisor read and
 * before the command result is reported.
 *
 * Three passes: the app's exact `.env` values, the server redactor's pattern
 * families, and a high-entropy pass. A read that cannot load the secret set fails
 * closed: the caller reports `redaction_failed` and no text.
 */
class DeviceRedactor(
    private val filesDir: File,
) {
    data class Redacted(
        val json: String,
        val redactions: Int,
    )

    class RedactionException(
        message: String,
    ) : Exception(message)

    fun redactLogs(
        app: String,
        raw: String,
    ): Redacted {
        val root = parse(raw)
        val output = root["output"]?.jsonPrimitive?.content ?: ""
        val (text, count) = redactText(app, output)
        val out =
            buildJsonObject {
                root.forEach { (key, value) -> if (key != "output") put(key, value) }
                put("output", text)
                put("redacted", true)
                put("redactions", count)
            }
        return Redacted(out.toString(), count)
    }

    fun redactEvents(
        app: String,
        raw: String,
    ): Redacted {
        val root = parse(raw)
        val events =
            root["events"]?.let { it as? kotlinx.serialization.json.JsonArray }
                ?: return Redacted(raw, 0)
        var total = 0
        val redacted =
            buildJsonArray {
                for (event in events) {
                    val obj = event.jsonObject
                    val detail = obj["detail"]?.jsonPrimitive?.content ?: ""
                    val (text, count) = redactText(app, detail)
                    total += count
                    add(
                        buildJsonObject {
                            obj.forEach { (key, value) -> if (key != "detail") put(key, value) }
                            put("detail", text)
                        },
                    )
                }
            }
        val out =
            buildJsonObject {
                root.forEach { (key, value) -> if (key != "events") put(key, value) }
                put("events", redacted)
                put("redacted", true)
                put("redactions", total)
            }
        return Redacted(out.toString(), total)
    }

    fun redactEnv(
        app: String,
        raw: String,
    ): Redacted {
        val root = parse(raw)
        val env = root["env"]?.jsonObject ?: return Redacted(raw, 0)
        var total = 0
        val redacted =
            buildJsonObject {
                env.forEach { (key, value) ->
                    val (text, count) = redactText(app, value.jsonPrimitive.content)
                    total += count
                    put(key, text)
                }
            }
        val out =
            buildJsonObject {
                root.forEach { (key, value) -> if (key != "env") put(key, value) }
                put("env", redacted)
                put("redacted", true)
                put("redactions", total)
            }
        return Redacted(out.toString(), total)
    }

    fun redactText(
        app: String,
        input: String,
    ): Pair<String, Int> {
        if (input.isEmpty()) return input to 0

        val secrets = loadSecrets(app)
        var text = input
        var count = 0

        // 1. Exact secret values, longest first so a value containing another is
        // fully masked.
        for ((key, value) in secrets.entries.sortedByDescending { it.value.length }) {
            if (value.length < 4) continue
            val occurrences = text.windowed(value.length).count { it == value }
            if (occurrences > 0) {
                val secretValue: String = value
                text = text.replace(secretValue, "[REDACTED:$key]")
                count += occurrences
            }
        }

        // 2. Pattern families, mirroring the server redactor.
        for (rule in PATTERN_RULES) {
            val matches = rule.regex.findAll(text).toList()
            if (matches.isEmpty()) continue
            count += matches.size
            text =
                rule.regex.replace(text) { match ->
                    rule.render(match)
                }
        }

        // 3. High entropy.
        text =
            HIGH_ENTROPY.replace(text) { match ->
                val token = match.value
                if (isHighEntropy(token)) {
                    count++
                    "[HIGH_ENTROPY_REDACTED]"
                } else {
                    token
                }
            }

        return text to count
    }

    private fun loadSecrets(app: String): Map<String, String> {
        val path = File(File(filesDir, "apps"), "$app/.env")
        if (!path.exists()) return emptyMap()
        if (!path.canRead()) throw RedactionException("cannot read $path")

        val secrets = linkedMapOf<String, String>()
        path.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachLine
            val equals = trimmed.indexOf('=')
            if (equals <= 0) return@forEachLine
            val key = trimmed.substring(0, equals).trim()
            val value = trimmed.substring(equals + 1).trim().trim('"', '\'')
            if (key.isNotEmpty() && value.isNotEmpty()) secrets[key] = value
        }
        return secrets
    }

    private fun parse(raw: String): JsonObject =
        try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            throw RedactionException("unreadable app text: ${e.message}")
        }

    private fun isHighEntropy(token: String): Boolean {
        if (token.length < 24) return false
        if (UUID.matches(token)) return false
        if (HEX_DIGEST.matches(token) && token.length in setOf(40, 64)) return false
        if (token.any { !it.isLetterOrDigit() && it !in "+/=_-" }) return false

        val classes =
            listOf(
                token.any { it.isLowerCase() },
                token.any { it.isUpperCase() },
                token.any { it.isDigit() },
            ).count { it }
        if (classes < 2) return false

        val entropy =
            token.groupingBy { it }.eachCount().values.sumOf { count ->
                val p = count.toDouble() / token.length
                -p * (ln(p) / ln(2.0))
            }
        return entropy >= 4.0
    }

    private data class PatternRule(
        val regex: Regex,
        val render: (MatchResult) -> String,
    )

    private companion object {
        val UUID =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        val HEX_DIGEST = Regex("^[0-9a-fA-F]+$")
        val HIGH_ENTROPY = Regex("[A-Za-z0-9+/=_-]{24,}")

        val PATTERN_RULES =
            listOf(
                PatternRule(
                    Regex(
                        "(?is)-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----.*?-----END (?:[A-Z0-9 ]+ )?PRIVATE KEY-----",
                    ),
                ) { "[PRIVATE_KEY_REDACTED]" },
                PatternRule(
                    Regex(
                        "(?i)\\b([a-z][a-z0-9+.-]*)://([^\\s/@:]*)(?::([^\\s/@]*))?@([^\\s/?#\"']*)",
                    ),
                ) { "[DB_CONNECTION_REDACTED]" },
                PatternRule(
                    Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b"),
                ) { "[JWT_REDACTED]" },
                PatternRule(
                    Regex(
                        "(?i)\\b(authorization|proxy-authorization|auth|x-api-key|x-auth-token)\\s*:\\s*(?:bearer|basic|token)?\\s*([\\S]{8,})",
                    ),
                ) { match -> "${match.groupValues[1]}: [REDACTED]" },
                PatternRule(
                    Regex("(?i)\\b(bearer|basic)\\s+([A-Za-z0-9\\-._~+/]{12,}=*)"),
                ) { match -> "${match.groupValues[1]} [REDACTED]" },
                PatternRule(
                    Regex(
                        "(?i)[\"']?\\b(api[_-]?key|apikey|api[_-]?secret|secret[_-]?key|secret|access[_-]?key[_-]?id|auth[_-]?token|access[_-]?token|refresh[_-]?token|token|password|passwd|pwd|credential|private[_-]?key)[\"']?\\s*[=:]\\s*[\"']?([^\\s\"',}]{4,})[\"']?",
                    ),
                ) { match -> "${match.groupValues[1]}=[REDACTED]" },
                PatternRule(
                    Regex("(?i)\\b[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+\\b"),
                ) { "[EMAIL_REDACTED]" },
            )
    }
}
