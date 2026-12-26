package com.vyzorix.connector.cloud

import android.content.Context
import java.net.URI
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import okhttp3.CertificatePinner

/**
 * TLS pinning for the cloud endpoint.
 *
 * The device already pins the server's **signing** key, so a server that is not the
 * real one cannot make it run a command. What that leaves is confidentiality: with
 * no transport pin, any CA in the system store — including a user-installed one —
 * can read telemetry, terminal I/O and logs in transit. This is the matching
 * control on the wire.
 *
 * Pins are SPKI SHA-256 hashes, supplied at build time so there is no fetch to
 * trust (a pin fetched over the channel it authenticates authenticates nothing).
 *
 * Pinning is **off** when the list is empty. That is deliberate: a wrong pin is an
 * outage the server cannot fix, because the device cannot reach it to be told. A
 * release enables it as a deliberate step, with the old and new pins overlapping
 * through a rotation. See `doc/TLS_PINNING.md`.
 */
object TlsPins {
    /** The host of [url], or "" when it is not a parseable URL. */
    fun hostOf(url: String): String = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    /** Splits a comma/semicolon/whitespace separated pin list. */
    fun parse(raw: String): List<String> =
        raw.split(',', ';', ' ', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * A pinner for [host], or null when [pins] is empty or the host is unknown.
     *
     * A pin may be written with or without the `sha256/` prefix; both forms mean the
     * same thing to [CertificatePinner].
     */
    fun pinner(
        host: String,
        pins: List<String>,
    ): CertificatePinner? {
        if (host.isEmpty() || pins.isEmpty()) return null

        val builder = CertificatePinner.Builder()
        pins.forEach { pin -> builder.add(host, if (pin.startsWith("sha256/")) pin else "sha256/$pin") }

        return builder.build()
    }

    /** The pin string for [certificate], as it would be written in the build config. */
    fun pinOf(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)

        return "sha256/" + Base64.getEncoder().encodeToString(digest)
    }

    // --- runtime pins, delivered inside the signed config ---------------------------

    private const val PREFS = "vyzorix.tls"
    private const val KEY_RUNTIME_PINS = "runtime_pins"

    /**
     * Pins learned from a verified config.
     *
     * The server signs the document, so these are authentic even though they arrive
     * over the transport they are meant to protect. They let a rotation reach the
     * fleet without a new APK; they take effect on the next connection, because the
     * OkHttp client is built once per connection.
     */
    fun runtime(context: Context): List<String> =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RUNTIME_PINS, null)
            ?.let(::parse)
            .orEmpty()

    /** Persists the pins from a verified config. True when the set changed. */
    fun setRuntime(
        context: Context,
        pins: List<String>,
    ): Boolean {
        val cleaned = parse(pins.joinToString(","))
        if (runtime(context) == cleaned) return false

        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RUNTIME_PINS, cleaned.joinToString(","))
            .apply()

        return true
    }

    /** Build-time pins plus the runtime ones, without duplicates. */
    fun effective(
        context: Context,
        buildPins: List<String>,
    ): List<String> = (buildPins + runtime(context)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}
