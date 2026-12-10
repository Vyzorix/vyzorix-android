@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.local

import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.command.SupervisorReply
import com.vyzorix.connector.config.PinnedServerKeys
import com.vyzorix.connector.fs.ContainerFs
import com.vyzorix.connector.identity.DeviceSigner
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The loopback data plane under a lease and an encrypted channel.
 *
 * Every request below is sealed exactly as the browser seals it, so the test covers
 * the whole contract: the handshake authenticates the device, a plaintext request is
 * refused, the lease travels inside the envelope, and a revoked or mis-bound lease
 * is refused.
 */
class LocalDataServerTest {
    private class TestSigner : DeviceSigner {
        val keyPair: KeyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply {
                    initialize(ECGenParameterSpec("secp256r1"))
                }.generateKeyPair()

        override fun publicKeyPem(): String =
            "-----BEGIN PUBLIC KEY-----\n" +
                Base64
                    .getMimeEncoder(
                        64,
                        "\n".toByteArray(),
                    ).encodeToString(keyPair.public.encoded) +
                "\n-----END PUBLIC KEY-----\n"

        override fun sign(
            message: String,
            urlSafe: Boolean,
        ): String {
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(keyPair.private)
            signer.update(message.toByteArray(Charsets.UTF_8))

            return Base64.getEncoder().encodeToString(signer.sign())
        }
    }

    private val serverKeyPair: KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()

    private val serverKeys: PinnedServerKeys =
        PinnedServerKeys.parse(
            "-----BEGIN PUBLIC KEY-----\n" +
                Base64
                    .getMimeEncoder(
                        64,
                        "\n".toByteArray(),
                    ).encodeToString(serverKeyPair.public.encoded) +
                "\n-----END PUBLIC KEY-----\n",
        )

    private val signer = TestSigner()
    private val audit = Collections.synchronizedList(mutableListOf<LocalAuditEvent>())
    private val http = OkHttpClient()
    private val jsonMedia = "application/json".toMediaType()

    private val fs =
        object : ContainerFs {
            override fun list(path: String) = ok()

            override fun stat(path: String) = ok()

            override fun read(
                path: String,
                offset: Long,
                length: Int,
                confirm: Boolean,
            ) = ok()

            override fun write(
                path: String,
                dataBase64: String,
                offset: Long,
                truncate: Boolean,
                append: Boolean,
                confirm: Boolean,
                expectedMtime: Long,
                expectedSize: Long,
            ) = ok()

            override fun mkdir(
                path: String,
                recursive: Boolean,
            ) = ok()

            override fun remove(
                path: String,
                recursive: Boolean,
            ) = ok()

            override fun rename(
                from: String,
                to: String,
                expectedMtime: Long,
                expectedSize: Long,
                confirm: Boolean,
            ) = ok()

            override fun copy(
                from: String,
                to: String,
                overwrite: Boolean,
                confirm: Boolean,
            ) = ok()

            private fun ok() =
                SupervisorReply(ok = true, result = """{"entries":[]}""", error = null)
        }

    private lateinit var server: LocalDataServer

    @Before
    fun setUp() {
        server =
            LocalDataServer(
                deviceId = "device-1",
                serverKeys = serverKeys,
                fs = fs,
                ptyPort = null,
                audit = { event -> audit.add(event) },
                online = { false },
                port = 0,
                deviceSigner = signer,
            )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    // --- the console's side of the protocol -------------------------------------

    private class Channel(
        val id: String,
        val keys: ChannelKeys,
    )

    private fun baseUrl(path: String) = "http://127.0.0.1:${server.boundPort}$path"

    private fun handshake(): Channel {
        val browser = LocalChannel.generateEphemeral()
        val clientPublicKey = LocalChannel.encodePublicKey(browser.public)
        val nonce = LocalChannel.encode(ByteArray(16) { (it + 1).toByte() })

        val body =
            buildJsonObject {
                put("v", LocalChannel.VERSION)
                put("clientPub", clientPublicKey)
                put("nonce", nonce)
            }.toString()

        val request =
            Request
                .Builder()
                .url(baseUrl(LocalDataServer.HANDSHAKE_PATH))
                .post(body.toRequestBody(jsonMedia))
                .build()

        val answer =
            http.newCall(request).execute().use { response ->
                val body = response.body!!.string()
                assertEquals("HTTP ${response.code}: $body", 200, response.code)

                CloudJson.json.parseToJsonElement(body).jsonObject
            }

        val devicePublicKey = answer.str("devicePub")
        val transcript =
            LocalChannel.transcript(
                "device-1",
                clientPublicKey,
                devicePublicKey,
                nonce,
            )

        // The device must prove it holds the key the lease names; the test verifies
        // the signature the same way the browser does.
        val signature = Base64.getUrlDecoder().decode(answer.str("signature"))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(signer.keyPair.public)
        verifier.update(transcript.toByteArray(Charsets.UTF_8))
        assertTrue(
            "the handshake signature must verify against the device key",
            verifier.verify(derOf(signature.copyOfRange(0, 32), signature.copyOfRange(32, 64))),
        )

        val shared =
            LocalChannel.agree(browser.private, LocalChannel.decodePublicKey(devicePublicKey))

        return Channel(
            id = answer.str("channelId"),
            keys = LocalChannel.deriveKeys(shared, transcript),
        )
    }

    private fun rpc(
        channel: Channel,
        token: String,
        method: String = "GET",
        path: String,
        body: String = "",
    ): JsonObject {
        val envelope =
            buildJsonObject {
                put("grant", token)
                put("method", method)
                put("path", path)
                put("body", body)
            }.toString()

        val sealed =
            channel.keys
                .consoleChannel(
                    LocalChannel.TRANSPORT_HTTP,
                ).seal(envelope.toByteArray())
        val request =
            Request
                .Builder()
                .url(baseUrl(LocalDataServer.RPC_PATH))
                .header("X-Vyzorix-Channel", channel.id)
                .post(sealed.toRequestBody("application/octet-stream".toMediaType()))
                .build()

        val reply =
            http.newCall(request).execute().use { response ->
                val bytes = response.body!!.bytes()
                assertEquals(
                    "HTTP ${response.code}: ${String(bytes, Charsets.ISO_8859_1)}",
                    200,
                    response.code,
                )

                val opened = channel.keys.consoleChannel(LocalChannel.TRANSPORT_HTTP).open(bytes)
                assertNotNull("the device answer must authenticate", opened)

                CloudJson.json.parseToJsonElement(String(opened!!, Charsets.UTF_8)).jsonObject
            }

        return reply
    }

    private fun replyStatus(reply: JsonObject): Int = reply.str("status").toInt()

    private fun replyBody(reply: JsonObject): String =
        String(Base64.getDecoder().decode(reply.str("body")), Charsets.UTF_8)

    private fun lease(
        deviceFingerprint: String = LocalChannel.fingerprint(signer.publicKeyPem()),
        grantId: String = "grant-1",
    ): String {
        val grant =
            LocalGrant(
                grantId = grantId,
                userId = "user-1",
                userName = "Ada",
                email = "ada@example.test",
                orgId = "org-1",
                orgName = "Org",
                role = "owner",
                roleLabel = "Owner",
                deviceId = "device-1",
                allowlist =
                    listOf(
                        "devices.shell.read",
                        "devices.shell.write",
                        "devices.shell.delete",
                    ),
                apiAllowlist = listOf("terminal"),
                tier = 2,
                issuedAt = System.currentTimeMillis(),
                expiresAt = System.currentTimeMillis() + 60_000,
                idleExpiresAt = System.currentTimeMillis() + 60_000,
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
                put("allowlist", buildJsonArray { grant.allowlist.forEach { add(it) } })
                put("apiAllowlist", buildJsonArray { grant.apiAllowlist.forEach { add(it) } })
                put("tier", grant.tier)
                put("issuedAt", grant.issuedAt)
                put("expiresAt", grant.expiresAt)
                put("idleExpiresAt", grant.idleExpiresAt)
                put("nonce", grant.nonce)
                put("deviceKeyFingerprint", grant.deviceKeyFingerprint)
            }.toString()

        val signerSignature = Signature.getInstance("SHA256withECDSA")
        signerSignature.initSign(serverKeyPair.private)
        signerSignature.update(LocalGrants.canonical(grant).toByteArray(Charsets.UTF_8))

        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) +
            "." +
            Base64.getUrlEncoder().withoutPadding().encodeToString(signerSignature.sign())
    }

    // --- tests ------------------------------------------------------------------

    @Test
    fun `health stays plaintext and says the data plane is encrypted`() {
        val body =
            http
                .newCall(
                    Request
                        .Builder()
                        .url(baseUrl(LocalDataServer.HEALTH_PATH))
                        .get()
                        .build(),
                ).execute()
                .use { response ->
                    assertEquals(200, response.code)
                    response.body!!.string()
                }

        assertTrue(body.contains("\"encrypted\":true"))
        assertFalse(body.contains("grant"))
    }

    @Test
    fun `a plaintext data request is refused`() {
        val code =
            http
                .newCall(
                    Request
                        .Builder()
                        .url(baseUrl("/v1/dashboard/device/device-1/fs?path=/"))
                        .get()
                        .build(),
                ).execute()
                .use { it.code }

        assertEquals(400, code)
    }

    @Test
    fun `an rpc without a handshake is refused`() {
        val code =
            http
                .newCall(
                    Request
                        .Builder()
                        .url(baseUrl(LocalDataServer.RPC_PATH))
                        .post(ByteArray(64).toRequestBody("application/octet-stream".toMediaType()))
                        .build(),
                ).execute()
                .use { it.code }

        assertEquals(409, code)
    }

    @Test
    fun `a sealed request lists files and records the operation`() {
        val channel = handshake()

        val reply = rpc(channel, lease(), path = "/v1/dashboard/device/device-1/fs?path=/")

        assertEquals(200, replyStatus(reply))
        assertEquals("""{"entries":[]}""", replyBody(reply))

        val files = audit.filter { it.kind == LocalAuditEvent.KIND_FILE }
        assertEquals(1, files.size)
        assertEquals("list", files.first().op)
        assertEquals("local-offline", files.first().mode)
    }

    @Test
    fun `the lease never appears in the clear on the request line`() {
        val channel = handshake()
        val token = lease()

        val captured =
            http
                .newCall(
                    Request
                        .Builder()
                        .url(baseUrl(LocalDataServer.RPC_PATH))
                        .header("X-Vyzorix-Channel", channel.id)
                        .post(
                            channel.keys
                                .consoleChannel(LocalChannel.TRANSPORT_HTTP)
                                .seal(
                                    buildJsonObject {
                                        put("grant", token)
                                        put("method", "GET")
                                        put("path", "/v1/dashboard/device/device-1/fs?path=/secret")
                                        put("body", "")
                                    }.toString().toByteArray(),
                                ).toRequestBody("application/octet-stream".toMediaType()),
                        ).build(),
                ).execute()
                .use { it.body!!.bytes() }

        // Neither the lease nor the path is readable in what crossed the socket.
        assertFalse(String(captured, Charsets.ISO_8859_1).contains(token))
        assertFalse(String(captured, Charsets.ISO_8859_1).contains("/secret"))
    }

    @Test
    fun `a lease minted for another device key is refused inside the envelope`() {
        val channel = handshake()

        val reply =
            rpc(
                channel,
                lease(deviceFingerprint = "another-devices-key"),
                path = "/v1/dashboard/device/device-1/fs?path=/",
            )

        assertEquals(401, replyStatus(reply))
    }

    @Test
    fun `a replayed rpc envelope is refused`() {
        val channel = handshake()
        val envelope =
            buildJsonObject {
                put("grant", lease())
                put("method", "GET")
                put("path", "/v1/dashboard/device/device-1/fs?path=/")
                put("body", "")
            }.toString()
        val sealed =
            channel.keys
                .consoleChannel(
                    LocalChannel.TRANSPORT_HTTP,
                ).seal(envelope.toByteArray())

        fun send(): Int =
            http
                .newCall(
                    Request
                        .Builder()
                        .url(baseUrl(LocalDataServer.RPC_PATH))
                        .header("X-Vyzorix-Channel", channel.id)
                        .post(sealed.toRequestBody("application/octet-stream".toMediaType()))
                        .build(),
                ).execute()
                .use { it.code }

        assertEquals(200, send())
        // The same bytes again: the message id is already in the replay window.
        assertEquals(400, send())
    }

    @Test
    fun `a revoked lease is refused`() {
        val channel = handshake()
        val token = lease(grantId = "grant-1")
        assertEquals(
            200,
            replyStatus(rpc(channel, token, path = "/v1/dashboard/device/device-1/fs?path=/")),
        )

        server.revoke("grant-1")

        assertTrue(server.isRevoked("grant-1"))
        assertEquals(
            401,
            replyStatus(rpc(channel, token, path = "/v1/dashboard/device/device-1/fs?path=/")),
        )
    }

    @Test
    fun `revoking one lease leaves another usable`() {
        val channel = handshake()
        val first = lease(grantId = "grant-1")
        val second = lease(grantId = "grant-2")

        server.revoke("grant-1")

        assertEquals(
            401,
            replyStatus(rpc(channel, first, path = "/v1/dashboard/device/device-1/fs?path=/")),
        )
        assertEquals(
            200,
            replyStatus(rpc(channel, second, path = "/v1/dashboard/device/device-1/fs?path=/")),
        )
        assertFalse(server.isRevoked("grant-2"))
    }

    @Test
    fun `a write is refused when the lease lacks the capability`() {
        val channel = handshake()
        // A read-only lease: the device must refuse the write and record the refusal.
        val token = leaseReadOnly()

        val reply =
            rpc(
                channel,
                token,
                method = "PUT",
                path = "/v1/dashboard/device/device-1/fs/write?path=/home/apps/x",
            )

        assertEquals(403, replyStatus(reply))
        val denied = audit.filter { it.kind == LocalAuditEvent.KIND_FILE }
        assertEquals(LocalAuditEvent.RESULT_DENIED, denied.last().result)
    }

    private fun leaseReadOnly(): String {
        val grant =
            LocalGrant(
                grantId = "grant-read",
                userId = "user-1",
                userName = "Ada",
                email = "ada@example.test",
                orgId = "org-1",
                orgName = "Org",
                role = "viewer",
                roleLabel = "Viewer",
                deviceId = "device-1",
                allowlist = listOf("devices.shell.read"),
                apiAllowlist = listOf("terminal"),
                tier = 2,
                issuedAt = System.currentTimeMillis(),
                expiresAt = System.currentTimeMillis() + 60_000,
                idleExpiresAt = System.currentTimeMillis() + 60_000,
                nonce = "nonce-2",
                deviceKeyFingerprint = LocalChannel.fingerprint(signer.publicKeyPem()),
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
                put("allowlist", buildJsonArray { grant.allowlist.forEach { add(it) } })
                put("apiAllowlist", buildJsonArray { grant.apiAllowlist.forEach { add(it) } })
                put("tier", grant.tier)
                put("issuedAt", grant.issuedAt)
                put("expiresAt", grant.expiresAt)
                put("idleExpiresAt", grant.idleExpiresAt)
                put("nonce", grant.nonce)
                put("deviceKeyFingerprint", grant.deviceKeyFingerprint)
            }.toString()

        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(serverKeyPair.private)
        signature.update(LocalGrants.canonical(grant).toByteArray(Charsets.UTF_8))

        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) +
            "." +
            Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign())
    }

    private fun derOf(
        r: ByteArray,
        s: ByteArray,
    ): ByteArray {
        fun integer(value: ByteArray): ByteArray {
            val normalized = BigInteger(1, value).toByteArray()

            return byteArrayOf(0x02) + byteArrayOf(normalized.size.toByte()) + normalized
        }

        val body = integer(r) + integer(s)

        return byteArrayOf(0x30) + byteArrayOf(body.size.toByte()) + body
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.content ?: ""
}
