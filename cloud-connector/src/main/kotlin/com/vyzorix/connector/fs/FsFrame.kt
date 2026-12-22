package com.vyzorix.connector.fs

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The binary filesystem frame, mirrored from the server's `internal/ws/fs_frame.go`.
 *
 * ## Why binary, when the request was JSON
 *
 * The metadata of an fs request is small and arbitrary — an op, a path, and an args map
 * whose shape differs per op — so it stays JSON: a second, binary schema for it would be
 * one more thing to keep in step, and the fields cost tens of bytes. The **file bytes**
 * are what cost: a JSON frame carries them base64-encoded, which is a third more wire for
 * every read and every write, and a decode/encode copy at each end. They travel raw here.
 *
 * ## Wire format
 *
 *     [1B channel][1B type][4B length][payload...]
 *
 * The channel byte is what the socket reads first, and it selects the header layout: the
 * PTY channel keeps its 2-byte length because its payload is bounded at 64 KiB, while this
 * channel needs 4 bytes because one frame may carry a whole 8 MiB read.
 *
 * The payload is a small JSON header followed by the raw body:
 *
 *     [2B headerLen][header JSON][body bytes]
 *
 * A REQUEST header is `{"requestId","op","path","args"}`, and its body is the bytes to
 * write (op=write) or empty. A RESULT header is `{"requestId","ok","error"?,"size","eof"}`
 * and its body is the bytes read (op=read) or empty. `size` is the body length as the
 * sender counted it, so a truncated frame is caught rather than reported as a short read.
 *
 * Every bound is enforced on both sides: a peer cannot make this side allocate by claiming
 * a huge frame, and a frame that breaks the format is dropped rather than closing the
 * socket — the same rule the PTY channel follows.
 */
object FsFrame {
    /** The channel byte, beside the PTY channel's 0x01. */
    const val CHANNEL_FS: Byte = 0x02

    const val TYPE_REQUEST: Byte = 0x01
    const val TYPE_RESULT: Byte = 0x02

    /** channel + type + 4-byte length. */
    const val HEADER_SIZE = 6

    /** Bounds the JSON header; the largest real header is a few hundred bytes. */
    const val MAX_HEADER = 64 * 1024

    /** Bounds the raw body: one whole bulk read, which is the largest thing sent. */
    const val MAX_BODY = 8 * 1024 * 1024

    /** The largest frame either side will accept. */
    const val MAX_FRAME = HEADER_SIZE + 2 + MAX_HEADER + MAX_BODY

    private const val UINT32_MASK = 0xFFFFFFFFL
    private const val BYTE_MASK = 0xFF

    /** One decoded frame: its type, its JSON header, and the raw bytes that followed. */
    data class Frame(
        val type: Byte,
        val header: String,
        val body: ByteArray,
    ) {
        // A data class with a ByteArray needs content equality, or two identical frames
        // compare unequal. Used by the tests.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false

            return type == other.type &&
                header == other.header &&
                body.contentEquals(other.body)
        }

        override fun hashCode(): Int {
            var result = type.toInt()
            result = 31 * result + header.hashCode()
            result = 31 * result + body.contentHashCode()

            return result
        }
    }

    /** Raised on a malformed frame. The frame is dropped; the connection stays up. */
    class MalformedFrame(
        message: String,
    ) : Exception(message)

    /** The channel byte of [raw], or null when the frame is too short to carry one. */
    fun channelOf(raw: ByteArray): Byte? = if (raw.isEmpty()) null else raw[0]

    /** True when [raw] is addressed to this channel. */
    fun isFsFrame(raw: ByteArray): Boolean = channelOf(raw) == CHANNEL_FS

    fun encodeResult(
        header: String,
        body: ByteArray = ByteArray(0),
    ): ByteArray = encode(TYPE_RESULT, header, body)

    fun encode(
        type: Byte,
        header: String,
        body: ByteArray,
    ): ByteArray {
        val headerBytes = header.toByteArray(Charsets.UTF_8)
        require(headerBytes.size <= MAX_HEADER) {
            "fs header ${headerBytes.size} exceeds max $MAX_HEADER"
        }
        require(body.size <= MAX_BODY) { "fs body ${body.size} exceeds max $MAX_BODY" }

        val payloadSize = 2 + headerBytes.size + body.size
        val out = ByteBuffer.allocate(HEADER_SIZE + payloadSize).order(ByteOrder.BIG_ENDIAN)
        out.put(CHANNEL_FS)
        out.put(type)
        out.putInt(payloadSize)
        out.putShort(headerBytes.size.toShort())
        out.put(headerBytes)
        out.put(body)

        return out.array()
    }

    /**
     * Decodes one frame. Throws [MalformedFrame] on a bad header or an over-large length.
     *
     * The length checks live in [checkDeclaredLength] so this function reads as the
     * parse it is; each bound is still enforced here, before anything is sliced.
     */
    fun decode(raw: ByteArray): Frame {
        val header = readHeader(raw)
        val payloadSize = checkDeclaredLength(raw, header.declared)
        val headerLength = readHeaderLength(raw, payloadSize)

        val headerStart = HEADER_SIZE + 2
        val bodyStart = headerStart + headerLength

        return Frame(
            type = header.type,
            header = String(raw, headerStart, headerLength, Charsets.UTF_8),
            body = raw.copyOfRange(bodyStart, HEADER_SIZE + payloadSize),
        )
    }

    /** The channel, type and declared payload length of a frame. */
    private class Header(
        val type: Byte,
        val declared: Long,
    )

    private fun readHeader(raw: ByteArray): Header {
        if (raw.size < HEADER_SIZE) throw MalformedFrame("frame shorter than header")

        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val channel = buffer.get()
        if (channel != CHANNEL_FS) throw MalformedFrame("frame is on channel $channel, not fs")

        val type = buffer.get()
        if (type != TYPE_REQUEST && type != TYPE_RESULT) {
            throw MalformedFrame("unknown fs frame type $type")
        }

        return Header(type, buffer.int.toLong() and UINT32_MASK)
    }

    /** Validates the declared payload against the bounds and the buffer; returns it. */
    private fun checkDeclaredLength(
        raw: ByteArray,
        declared: Long,
    ): Int {
        if (declared > MAX_FRAME - HEADER_SIZE) {
            throw MalformedFrame(
                "frame declares $declared payload bytes, max is ${MAX_FRAME - HEADER_SIZE}",
            )
        }
        if (raw.size < HEADER_SIZE + declared) {
            throw MalformedFrame(
                "frame declares $declared payload bytes but carries ${raw.size - HEADER_SIZE}",
            )
        }

        val payloadSize = declared.toInt()
        if (payloadSize < 2) throw MalformedFrame("payload is shorter than the header length")

        return payloadSize
    }

    /** The JSON header's length, validated against its own bound and the payload. */
    private fun readHeaderLength(
        raw: ByteArray,
        payloadSize: Int,
    ): Int {
        val headerLength =
            ((raw[HEADER_SIZE].toInt() and BYTE_MASK) shl 8) or
                (raw[HEADER_SIZE + 1].toInt() and BYTE_MASK)

        if (headerLength > MAX_HEADER) {
            throw MalformedFrame("header declares $headerLength bytes, max is $MAX_HEADER")
        }
        if (2 + headerLength > payloadSize) {
            throw MalformedFrame(
                "header declares $headerLength bytes but the payload is $payloadSize",
            )
        }

        return headerLength
    }
}
