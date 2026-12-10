package com.vyzorix.connector.local

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The binary frame format for the local screen data plane.
 *
 * Mirrors `PtyFrame`: `[1B channel][1B type][2B length][payload]`. The channel is
 * `0x02` so one sealed socket carries terminal frames (`0x01`), screen frames
 * (`0x02`) and JSON control without a wrapper.
 *
 * Video and input payloads are screen-prefixed (`[1B idLen][id][body]`) because one
 * socket multiplexes both panes. Icons are package-prefixed with a `uint16`
 * because a package name is longer than 255 bytes in theory and a `uint16` costs
 * nothing.
 */
object ScreenFrames {
    const val CHANNEL: Byte = 0x02

    const val TYPE_VIDEO_CONFIG: Byte = 0x01
    const val TYPE_VIDEO_FRAME: Byte = 0x02
    const val TYPE_JPEG_FRAME: Byte = 0x03
    const val TYPE_INPUT: Byte = 0x04
    const val TYPE_ACK: Byte = 0x05
    const val TYPE_ERROR: Byte = 0x06
    const val TYPE_ICON: Byte = 0x07

    const val HEADER_SIZE = 4
    const val MAX_PAYLOAD = 1 shl 20

    const val ACTION_TAP: Byte = 1
    const val ACTION_DOWN: Byte = 2
    const val ACTION_MOVE: Byte = 3
    const val ACTION_UP: Byte = 4
    const val ACTION_SWIPE: Byte = 5
    const val ACTION_KEY: Byte = 6
    const val ACTION_TEXT: Byte = 7

    data class Frame(
        val channel: Byte,
        val type: Byte,
        val payload: ByteArray,
    )

    fun encode(
        type: Byte,
        payload: ByteArray,
    ): ByteArray {
        require(
            payload.size <= MAX_PAYLOAD,
        ) { "screen payload ${payload.size} exceeds $MAX_PAYLOAD" }

        val out = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.put(CHANNEL)
        out.put(type)
        out.putShort(payload.size.toShort())
        out.put(payload)

        return out.array()
    }

    /** A video or JPEG frame for one screen. */
    fun video(
        screenId: String,
        type: Byte,
        bytes: ByteArray,
    ): ByteArray {
        val id = screenId.toByteArray(Charsets.UTF_8)
        require(id.size <= 255) { "screen id too long" }

        val payload = ByteArray(1 + id.size + bytes.size)
        payload[0] = id.size.toByte()
        id.copyInto(payload, 1)
        bytes.copyInto(payload, 1 + id.size)

        return encode(type, payload)
    }

    /** An icon PNG for one package. */
    fun icon(
        packageName: String,
        png: ByteArray,
    ): ByteArray {
        val name = packageName.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + name.size + png.size)
        payload[0] = ((name.size ushr 8) and 0xFF).toByte()
        payload[1] = (name.size and 0xFF).toByte()
        name.copyInto(payload, 2)
        png.copyInto(payload, 2 + name.size)

        return encode(TYPE_ICON, payload)
    }

    fun decode(bytes: ByteArray): Frame? {
        if (bytes.size < HEADER_SIZE) return null
        val length = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        if (length > MAX_PAYLOAD || bytes.size < HEADER_SIZE + length) return null

        return Frame(
            channel = bytes[0],
            type = bytes[1],
            payload = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + length),
        )
    }

    /** `[1B idLen][id][body]` for video and input payloads. */
    fun splitScreenId(payload: ByteArray): Pair<String, ByteArray>? {
        if (payload.isEmpty()) return null
        val length = payload[0].toInt() and 0xFF
        if (payload.size < 1 + length) return null

        return String(payload, 1, length, Charsets.UTF_8) to
            payload.copyOfRange(1 + length, payload.size)
    }

    /** `[2B pkgLen][pkg][png]` for an icon frame. */
    fun splitIcon(payload: ByteArray): Pair<String, ByteArray>? {
        if (payload.size < 2) return null
        val length = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (payload.size < 2 + length) return null

        return String(payload, 2, length, Charsets.UTF_8) to
            payload.copyOfRange(2 + length, payload.size)
    }

    /**
     * `[1B action][2B x][2B y][2B x2][2B y2][2B durationMs][extra]`.
     *
     * Coordinates are `uint16` normalized to 0..65535 so the device maps them
     * without knowing the canvas size.
     */
    fun inputPayload(
        action: Byte,
        x: Int,
        y: Int,
        x2: Int = 0,
        y2: Int = 0,
        durationMs: Int = 0,
        extra: ByteArray = ByteArray(0),
    ): ByteArray {
        val payload =
            ByteArray(11 + extra.size).also { buffer ->
                buffer[0] = action
                putShort(buffer, 1, x)
                putShort(buffer, 3, y)
                putShort(buffer, 5, x2)
                putShort(buffer, 7, y2)
                putShort(buffer, 9, durationMs)
                extra.copyInto(buffer, 11)
            }

        return payload
    }

    fun shortAt(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        if (bytes.size < offset + 2) return 0

        return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }

    private fun putShort(
        buffer: ByteArray,
        offset: Int,
        value: Int,
    ) {
        buffer[offset] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 1] = (value and 0xFF).toByte()
    }
}
