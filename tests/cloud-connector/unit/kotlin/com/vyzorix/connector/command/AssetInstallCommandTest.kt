@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.command

import com.vyzorix.connector.update.AssetInstallRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssetInstallCommandTest {
    private fun executor(
        onInstall: (AssetInstallRequest) -> Boolean = { true },
    ): AssetInstallCommand = AssetInstallCommand { request -> onInstall(request) }

    @Test
    fun `parses the wire args`() {
        val request =
            executor().parse(
                """{"kind":"adb","name":"adb-arm64.tar.gz","url":"https://example/adb","sha256":"abc","sizeBytes":9505403,"arch":"arm64","version":"runtime-assets-20261203"}""",
            )

        assertEquals("adb", request?.kind)
        assertEquals("adb-arm64.tar.gz", request?.name)
        assertEquals("https://example/adb", request?.url)
        assertEquals("abc", request?.sha256)
        assertEquals(9505403L, request?.sizeBytes)
        assertEquals("arm64", request?.arch)
        assertEquals("runtime-assets-20261203", request?.version)
    }

    @Test
    fun `refuses args without the fields an install needs`() {
        assertNull(executor().parse("""{"kind":"adb"}"""))
        assertNull(executor().parse("not json"))
    }

    @Test
    fun `refuses a field that is not a primitive instead of throwing`() {
        assertNull(
            executor().parse(
                """{"kind":{"nested":true},"name":"n","url":"https://e/x","sha256":"s"}""",
            ),
        )
    }

    @Test
    fun `refuses a url the device cannot fetch`() {
        assertNull(
            executor().parse(
                """{"kind":"cli","name":"n","url":"file:///etc/passwd","sha256":"s"}""",
            ),
        )
    }

    @Test
    fun `refuses a cleartext url`() {
        assertNull(
            executor().parse(
                """{"kind":"cli","name":"n","url":"http://example/x","sha256":"s"}""",
            ),
        )
    }

    @Test
    fun `reports accepted and hands the request to the app`() {
        var seen: AssetInstallRequest? = null
        val args = """{"kind":"cli","name":"c.tgz","url":"https://example/c","sha256":"def"}"""
        val outcome =
            executor { request ->
                seen = request
                true
            }.execute(args)

        assertTrue(outcome.success)
        assertEquals("cli", seen?.kind)
        assertEquals("accepted: cli c.tgz", outcome.output)
    }

    @Test
    fun `reports a refusal when an install is already running`() {
        val outcome =
            executor { false }
                .execute(
                    """{"kind":"cli","name":"c.tgz","url":"https://example/c","sha256":"def"}""",
                )

        assertEquals(false, outcome.success)
        assertEquals("another install is already running", outcome.output)
    }

    @Test
    fun `reports a failure for args it cannot parse`() {
        val outcome = executor().execute("""{"kind":"cli"}""")

        assertEquals(false, outcome.success)
        assertTrue(outcome.output.contains("kind, name, url and sha256"))
    }
}
