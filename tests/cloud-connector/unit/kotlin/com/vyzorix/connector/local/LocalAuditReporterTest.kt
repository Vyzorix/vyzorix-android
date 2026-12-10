package com.vyzorix.connector.local

import com.vyzorix.connector.cloud.DeviceRequestSigner
import com.vyzorix.connector.identity.DeviceSigner
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The offline audit buffer reaches the server, and only loses events the server took. */
class LocalAuditReporterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var queue: LocalAuditQueue

    private val signer =
        object : DeviceSigner {
            override fun publicKeyPem(): String = "unused"

            override fun sign(
                message: String,
                urlSafe: Boolean,
            ): String {
                val key =
                    KeyPairGenerator
                        .getInstance("EC")
                        .apply {
                            initialize(ECGenParameterSpec("secp256r1"))
                        }.generateKeyPair()
                val signature = Signature.getInstance("SHA256withECDSA")
                signature.initSign(key.private)
                signature.update(message.toByteArray())

                return Base64.getEncoder().encodeToString(signature.sign())
            }
        }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        queue = LocalAuditQueue(folder.newFile("audit.jsonl"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun reporter() =
        LocalAuditReporter(
            baseUrl = server.url("/").toString().trimEnd('/'),
            http = OkHttpClient(),
            deviceId = "device-1",
            signer = DeviceRequestSigner(signer, "device-1"),
            queue = queue,
        )

    private fun record(count: Int) {
        repeat(count) { index ->
            queue.record(
                LocalAuditEvent(
                    kind = LocalAuditEvent.KIND_SESSION,
                    userId = "user-1",
                    sessionId = "session-$index",
                    op = "open",
                    mode = "local-offline",
                ),
            )
        }
    }

    @Test
    fun `a successful flush posts the batch and clears it`() {
        record(2)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":2}"""))

        val flushed = reporter().flush()

        assertEquals(2, flushed)
        assertEquals(0, queue.size())

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/device/device-1/terminal/local-audit", request.path)
        assertTrue(request.getHeader("X-Vyzorix-Signature") != null)
        assertTrue(request.body.readUtf8().contains("local-offline"))
    }

    @Test
    fun `a refused flush keeps the events for the next attempt`() {
        record(1)
        server.enqueue(MockResponse().setResponseCode(503))

        val flushed = reporter().flush()

        assertEquals(0, flushed)
        assertEquals(1, queue.size())
    }

    @Test
    fun `an empty queue makes no request`() {
        assertEquals(0, reporter().flush())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `one flush is bounded`() {
        record(250)
        server.enqueue(MockResponse().setResponseCode(200))

        val flushed = reporter().flush()

        assertEquals(200, flushed)
        assertEquals(50, queue.size())
    }
}
