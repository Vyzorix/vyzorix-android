package com.vyzorix.connector.fs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The binary fs frame, round-tripped and bounded.
 *
 * The two things worth pinning are the ones that would corrupt a file silently: a body
 * that comes back changed, and a declared length the decoder trusts past its own buffer.
 */
class FsFrameTest {
    @Test
    fun `a request round-trips with its raw body`() {
        val body = ByteArray(70_000) { (it % 251).toByte() }
        val header = "{\"requestId\":\"r1\",\"op\":\"write\",\"path\":\"/x\"}"

        val frame = FsFrame.decode(FsFrame.encode(FsFrame.TYPE_REQUEST, header, body))

        assertEquals(FsFrame.TYPE_REQUEST, frame.type)
        assertEquals(header, frame.header)
        assertArrayEquals(body, frame.body)
    }

    @Test
    fun `a result round-trips with an empty body`() {
        val header = "{\"requestId\":\"r1\",\"ok\":true,\"result\":{\"path\":\"/\"}}"

        val frame = FsFrame.decode(FsFrame.encodeResult(header))

        assertEquals(FsFrame.TYPE_RESULT, frame.type)
        assertEquals(header, frame.header)
        assertEquals(0, frame.body.size)
    }

    @Test
    fun `the channel byte identifies an fs frame`() {
        val frame = FsFrame.encode(FsFrame.TYPE_REQUEST, "{}", ByteArray(0))

        assertEquals(FsFrame.CHANNEL_FS, FsFrame.channelOf(frame))
        assertTrue(FsFrame.isFsFrame(frame))
        assertFalse(
            "a PTY frame is not an fs frame",
            FsFrame.isFsFrame(byteArrayOf(0x01, 0x01, 0, 0)),
        )
        assertFalse(FsFrame.isFsFrame(ByteArray(0)))
        assertNull(FsFrame.channelOf(ByteArray(0)))
    }

    @Test
    fun `a frame on another channel is refused`() {
        val pty = byteArrayOf(0x01, 0x01, 0x00, 0x04, 0, 0, 0, 0)

        val failure = runCatching { FsFrame.decode(pty) }.exceptionOrNull()

        assertTrue(failure is FsFrame.MalformedFrame)
    }

    @Test
    fun `a frame shorter than its header is refused`() {
        val failure = runCatching { FsFrame.decode(byteArrayOf(0x02, 0x01, 0)) }.exceptionOrNull()

        assertTrue(failure is FsFrame.MalformedFrame)
    }

    @Test
    fun `a declared length past the buffer is refused, not trusted`() {
        // channel, type, then a length of 4 GiB with no payload behind it.
        val hostile =
            byteArrayOf(0x02, 0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())

        val failure = runCatching { FsFrame.decode(hostile) }.exceptionOrNull()

        assertTrue(failure is FsFrame.MalformedFrame)
        assertTrue(failure!!.message!!.contains("declares"))
    }

    @Test
    fun `an over-large body is refused at encode time`() {
        val tooBig = ByteArray(FsFrame.MAX_BODY + 1)

        val failure =
            runCatching { FsFrame.encodeResult("{}", tooBig) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun `an unknown frame type is refused`() {
        val frame = FsFrame.encode(FsFrame.TYPE_REQUEST, "{}", ByteArray(0))
        frame[1] = 0x7F

        val failure = runCatching { FsFrame.decode(frame) }.exceptionOrNull()

        assertTrue(failure is FsFrame.MalformedFrame)
    }
}
