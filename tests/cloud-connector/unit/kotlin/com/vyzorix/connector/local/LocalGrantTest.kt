@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.local

import com.vyzorix.connector.config.PinnedServerKeys
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalGrantTest {
    private val keyPair: KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()

    /** The device identity key the lease is bound to. */
    private val deviceKeyPair: KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()

    private val devicePem: String =
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64
                .getMimeEncoder(
                    64,
                    "\n".toByteArray(),
                ).encodeToString(deviceKeyPair.public.encoded) +
            "\n-----END PUBLIC KEY-----\n"

    private val deviceFingerprint: String = LocalChannel.fingerprint(devicePem)

    private val keys: PinnedServerKeys =
        PinnedServerKeys.parse(
            "-----BEGIN PUBLIC KEY-----\n" +
                Base64
                    .getMimeEncoder(
                        64,
                        "\n".toByteArray(),
                    ).encodeToString(keyPair.public.encoded) +
                "\n-----END PUBLIC KEY-----\n",
        )

    private fun token(
        deviceId: String = "device-1",
        expiresAt: Long = System.currentTimeMillis() + 60_000,
    ): String {
        val grant =
            LocalGrant(
                grantId = "grant-1",
                userId = "user-1",
                userName = "Ada",
                email = "ada@example.test",
                orgId = "org-1",
                orgName = "Org",
                role = "owner",
                roleLabel = "Owner",
                deviceId = deviceId,
                allowlist = listOf("devices.shell.read", "devices.shell.write"),
                apiAllowlist = listOf("terminal", "process_list"),
                tier = 2,
                issuedAt = System.currentTimeMillis(),
                expiresAt = expiresAt,
                idleExpiresAt = expiresAt,
                nonce = "nonce-1",
                deviceKeyFingerprint = deviceFingerprint,
            )

        val payload =
            buildJsonObject {
                put("grantId", grant.grantId)
                put("userId", grant.userId)
                put("userName", grant.userName)
                put("email", grant.email)
                put("orgId", grant.orgId)
                put("orgName", grant.orgName)
                put("role", grant.role)
                put("roleLabel", grant.roleLabel)
                put("deviceId", grant.deviceId)
                put(
                    "allowlist",
                    buildJsonArray { grant.allowlist.forEach { add(it) } },
                )
                put(
                    "apiAllowlist",
                    buildJsonArray { grant.apiAllowlist.forEach { add(it) } },
                )
                put("tier", grant.tier)
                put("issuedAt", grant.issuedAt)
                put("expiresAt", grant.expiresAt)
                put("idleExpiresAt", grant.idleExpiresAt)
                put("nonce", grant.nonce)
                put("deviceKeyFingerprint", grant.deviceKeyFingerprint)
            }.toString()

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(LocalGrants.canonical(grant).toByteArray(Charsets.UTF_8))
        val signature = signer.sign()

        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) +
            "." +
            Base64.getUrlEncoder().withoutPadding().encodeToString(signature)
    }

    @Test
    fun `a valid grant verifies`() {
        val grant = LocalGrants.verify(token(), "device-1", keys, deviceFingerprint)

        assertNotNull(grant)
        assertEquals("user-1", grant?.userId)
        assertEquals(listOf("devices.shell.read", "devices.shell.write"), grant?.allowlist)
        assertEquals(listOf("terminal", "process_list"), grant?.apiAllowlist)
    }

    @Test
    fun `a grant for another device is refused`() {
        assertNull(
            LocalGrants.verify(token(deviceId = "device-2"), "device-1", keys, deviceFingerprint),
        )
    }

    @Test
    fun `an expired grant is refused`() {
        assertNull(
            LocalGrants.verify(
                token(expiresAt = System.currentTimeMillis() - 1),
                "device-1",
                keys,
                deviceFingerprint,
            ),
        )
    }

    @Test
    fun `a tampered payload is refused`() {
        val valid = token()
        val payload = valid.substringBefore('.')
        val signature = valid.substringAfter('.')
        val decoded = String(Base64.getUrlDecoder().decode(payload))
        val tampered = decoded.replace("\"device-1\"", "\"device-9\"")
        val forged =
            Base64.getUrlEncoder().withoutPadding().encodeToString(tampered.toByteArray()) + "." +
                signature

        assertNull(LocalGrants.verify(forged, "device-9", keys, deviceFingerprint))
    }

    @Test
    fun `a lease minted for another device key is refused`() {
        // The console would pin that other key, so the channel could never be
        // authenticated: honouring the lease would only fail later.
        assertNull(LocalGrants.verify(token(), "device-1", keys, "another-devices-fingerprint"))
    }

    @Test
    fun `a lease with no key binding is refused`() {
        assertNull(LocalGrants.verify(token(), "device-1", keys, ""))
    }

    @Test
    fun `the canonical string carries the key fingerprint`() {
        val canonical =
            LocalGrants.canonical(
                LocalGrant(
                    grantId = "g",
                    userId = "u",
                    userName = "",
                    email = "",
                    orgId = "o",
                    orgName = "",
                    role = "",
                    roleLabel = "",
                    deviceId = "d",
                    allowlist = listOf("a"),
                    apiAllowlist = listOf("b"),
                    tier = 1,
                    issuedAt = 1,
                    expiresAt = 2,
                    idleExpiresAt = 3,
                    nonce = "n",
                    deviceKeyFingerprint = "fp",
                ),
            )

        assertTrue(canonical.endsWith("|n|fp"))
    }
}
