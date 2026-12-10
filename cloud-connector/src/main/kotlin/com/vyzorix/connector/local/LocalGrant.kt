package com.vyzorix.connector.local

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.config.PinnedServerKeys
import java.security.Signature
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The server-signed lease the device-local data plane runs under.
 *
 * The browser fetches it from the cloud while online and presents it on the
 * loopback port. The device verifies the signature against the pinned server key
 * and enforces the expiry itself, so the local port is never an authorization
 * bypass.
 */
data class LocalGrant(
    val grantId: String,
    val userId: String,
    val userName: String,
    val email: String,
    val orgId: String,
    val orgName: String,
    val role: String,
    val roleLabel: String,
    val deviceId: String,
    val allowlist: List<String>,
    val apiAllowlist: List<String>,
    val tier: Int,
    val issuedAt: Long,
    val expiresAt: Long,
    val idleExpiresAt: Long,
    val nonce: String,
    /**
     * Fingerprint of the device key the loopback session must prove it holds.
     *
     * The lease is signed by the server and verified here, so naming the key in it
     * is what lets the console pin the peer before any data is exchanged: a process
     * that hijacks port 8765 has no way to present this key.
     */
    val deviceKeyFingerprint: String,
)

object LocalGrants {
    /**
     * The canonical string the server signs. Mirrors
     * `crypto.LocalGrantCanonical` in the API byte for byte.
     */
    fun canonical(grant: LocalGrant): String =
        "local-grant|" +
            "${grant.grantId}|" +
            "${grant.userId}|" +
            "${grant.orgId}|" +
            "${grant.deviceId}|" +
            "${grant.allowlist.joinToString(",")}|" +
            "${grant.apiAllowlist.joinToString(",")}|" +
            "${grant.tier}|" +
            "${grant.issuedAt}|" +
            "${grant.expiresAt}|" +
            "${grant.idleExpiresAt}|" +
            "${grant.nonce}|" +
            grant.deviceKeyFingerprint

    /**
     * Verifies a token and returns the grant, or null when the signature, the
     * device binding, the key binding, or the expiry is wrong. Every failure is a
     * refusal.
     *
     * [ownKeyFingerprint] is this device's key fingerprint. A lease minted for a
     * different key is refused rather than honoured: the console would pin that
     * other key, so the session could never be authenticated, and accepting it
     * would only produce a channel that fails later.
     */
    fun verify(
        token: String,
        deviceId: String,
        serverKeys: PinnedServerKeys,
        ownKeyFingerprint: String,
        now: Long = System.currentTimeMillis(),
    ): LocalGrant? {
        val parts = token.split('.')
        if (parts.size != 2) return null

        val payload =
            try {
                Base64.getUrlDecoder().decode(parts[0])
            } catch (e: IllegalArgumentException) {
                return null
            }
        val signature =
            try {
                Base64.getUrlDecoder().decode(parts[1])
            } catch (e: IllegalArgumentException) {
                return null
            }

        val grant =
            try {
                parse(CloudJson.json.parseToJsonElement(String(payload, Charsets.UTF_8)).jsonObject)
            } catch (e: Exception) {
                return null
            }

        if (grant.deviceId != deviceId || now >= grant.expiresAt) return null
        if (ownKeyFingerprint.isEmpty() ||
            grant.deviceKeyFingerprint != ownKeyFingerprint
        ) {
            return null
        }

        val canonical = canonical(grant)
        val authentic =
            serverKeys.anyVerifies { key ->
                try {
                    val verifier = Signature.getInstance("SHA256withECDSA")
                    verifier.initVerify(key)
                    verifier.update(canonical.toByteArray(Charsets.UTF_8))
                    verifier.verify(signature)
                } catch (t: Throwable) {
                    false
                }
            }

        return if (authentic) grant else null
    }

    private fun parse(obj: JsonObject): LocalGrant =
        LocalGrant(
            grantId = obj.str("grantId"),
            userId = obj.str("userId"),
            userName = obj.str("userName"),
            email = obj.str("email"),
            orgId = obj.str("orgId"),
            orgName = obj.str("orgName"),
            role = obj.str("role"),
            roleLabel = obj.str("roleLabel"),
            deviceId = obj.str("deviceId"),
            allowlist = obj.strings("allowlist"),
            apiAllowlist = obj.strings("apiAllowlist"),
            tier = obj.int("tier"),
            issuedAt = obj.long("issuedAt"),
            expiresAt = obj.long("expiresAt"),
            idleExpiresAt = obj.long("idleExpiresAt"),
            nonce = obj.str("nonce"),
            deviceKeyFingerprint = obj.str("deviceKeyFingerprint"),
        )

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.content ?: ""

    private fun JsonObject.long(key: String): Long =
        (this[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L

    private fun JsonObject.int(key: String): Int =
        (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0

    private fun JsonObject.strings(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
}
