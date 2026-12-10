package com.vyzorix.connector.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalAuditQueueTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun event(
        sessionId: String = "session-1",
        at: Long = 0,
    ) = LocalAuditEvent(
        kind = LocalAuditEvent.KIND_SESSION,
        userId = "user-1",
        sessionId = sessionId,
        grantId = "grant-1",
        op = "open",
        at = at,
    )

    @Test
    fun `an event is stamped and kept in order`() {
        val queue = LocalAuditQueue(folder.newFile("audit.jsonl"), now = { 1234L })

        queue.record(event(sessionId = "a"))
        queue.record(event(sessionId = "b", at = 99))

        val pending = queue.pending()
        assertEquals(listOf("a", "b"), pending.map { it.sessionId })
        assertEquals(1234L, pending[0].at)
        assertEquals(99L, pending[1].at)
    }

    @Test
    fun `events survive a new instance over the same file`() {
        val file = folder.newFile("audit.jsonl")
        LocalAuditQueue(file).record(event())

        val reloaded = LocalAuditQueue(file)

        assertEquals(1, reloaded.size())
        assertEquals("user-1", reloaded.pending().first().userId)
    }

    @Test
    fun `the queue is bounded and drops the oldest`() {
        val queue = LocalAuditQueue(folder.newFile("audit.jsonl"), limit = 3)

        repeat(5) { index -> queue.record(event(sessionId = "s$index")) }

        assertEquals(3, queue.size())
        assertEquals(listOf("s2", "s3", "s4"), queue.pending().map { it.sessionId })
    }

    @Test
    fun `discard removes from the front and persists`() {
        val file = folder.newFile("audit.jsonl")
        val queue = LocalAuditQueue(file)
        repeat(3) { index -> queue.record(event(sessionId = "s$index")) }

        queue.discard(2)

        assertEquals(listOf("s2"), queue.pending().map { it.sessionId })
        assertEquals(listOf("s2"), LocalAuditQueue(file).pending().map { it.sessionId })
    }

    @Test
    fun `discard tolerates a larger count than the queue holds`() {
        val queue = LocalAuditQueue(folder.newFile("audit.jsonl"))
        queue.record(event())

        queue.discard(10)

        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun `an unreadable file loads as empty rather than failing`() {
        val file = folder.newFile("audit.jsonl")
        file.writeText("not json at all\n{\"kind\":\"session\",\"userId\":\"u\"}\n")

        val queue = LocalAuditQueue(file)

        assertEquals(1, queue.size())
        assertEquals("u", queue.pending().first().userId)
    }

    @Test
    fun `the default mode is local, not empty`() {
        assertFalse(event().mode.isEmpty())
        assertEquals("local", event().mode)
    }
}
