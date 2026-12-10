package com.vyzorix.connector.local

import com.vyzorix.connector.cloud.DeviceRequestSigner
import com.vyzorix.connector.identity.DeviceSigner
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A device learns about a lease revoked while it was offline. */
class LocalRevocationClientTest {
    private lateinit var server: MockWebServer

    private val signer =
        object : DeviceSigner {
            override fun publicKeyPem(): String = "unused"

            override fun sign(
                message: String,
                urlSafe: Boolean,
            ): String = "signature"
        }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client() =
        LocalRevocationClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            http = OkHttpClient(),
            deviceId = "device-1",
            signer = DeviceRequestSigner(signer, "device-1"),
        )

    @Test
    fun `it reads the revoked grant ids`() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"revocations":[{"grantId":"grant-1","deviceId":"device-1"},{"grantId":""}]}""",
            ),
        )

        assertEquals(listOf("grant-1"), client().fetch())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/v1/device/device-1/terminal/local-revocations", request.path)
        assertTrue(request.getHeader("X-Vyzorix-Signature") != null)
    }

    @Test
    fun `an unavailable server yields no revocations rather than failing`() {
        server.enqueue(MockResponse().setResponseCode(503))

        assertTrue(client().fetch().isEmpty())
    }

    @Test
    fun `an unreadable answer yields no revocations`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))

        assertTrue(client().fetch().isEmpty())
    }
}
