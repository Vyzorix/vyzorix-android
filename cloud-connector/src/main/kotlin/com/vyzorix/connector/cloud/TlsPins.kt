package com.vyzorix.connector.cloud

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
}
