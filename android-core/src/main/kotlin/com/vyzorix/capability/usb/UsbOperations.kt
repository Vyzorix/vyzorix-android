package com.vyzorix.capability.usb

import android.util.Base64
import org.json.JSONObject

/**
 * The transfer half of the USB pillar.
 *
 * Separate from [UsbHost]'s enumeration because the two live in different places:
 * enumeration is cheap and local, transfers need the `UsbDeviceConnection` and so
 * must run wherever the device was opened — the `:usb` owner process.
 */
interface UsbOperations {
    fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit>

    fun releaseInterface(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit>

    fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray>

    fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray>

    fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray>

    fun descriptors(name: String): UsbResult<String>
}

/** Executes operations against the host that owns the connection. */
class LocalUsbOperations(
    private val host: UsbHost,
) : UsbOperations {
    override fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit> = host.claim(name, interfaceId, force)

    override fun releaseInterface(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit> = host.release(name, interfaceId)

    override fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray> = host.control(name, spec)

    override fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = host.bulk(name, endpoint, data, length, timeoutMs)

    override fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = host.interrupt(name, endpoint, data, length, timeoutMs)

    override fun descriptors(name: String): UsbResult<String> = host.descriptors(name)
}

/**
 * The wire form of a transfer result.
 *
 * Binder cannot return a Kotlin sealed type, and a transfer has three outcomes the
 * caller must tell apart (bytes, text, failure), so the reply is one JSON envelope
 * rather than a nullable byte array with a side channel for the error.
 */
object UsbEnvelope {
    fun bytes(data: ByteArray): String =
        JSONObject()
            .put("ok", true)
            .put("data", Base64.encodeToString(data, Base64.NO_WRAP))
            .toString()

    fun text(text: String): String = JSONObject().put("ok", true).put("text", text).toString()

    fun unit(): String = JSONObject().put("ok", true).toString()

    fun error(error: UsbError): String =
        JSONObject()
            .put("ok", false)
            .put("kind", error.kind.name)
            .put("detail", error.detail)
            .toString()

    fun parse(json: String): UsbResult<Reply> {
        val object0 =
            runCatching { JSONObject(json) }.getOrNull()
                ?: return UsbResult.Err(
                    UsbError(UsbError.Kind.INTERNAL, "malformed reply from the usb owner"),
                )

        if (!object0.optBoolean("ok", false)) {
            val kind =
                runCatching { UsbError.Kind.valueOf(object0.optString("kind")) }
                    .getOrDefault(UsbError.Kind.INTERNAL)

            return UsbResult.Err(UsbError(kind, object0.optString("detail")))
        }

        val data =
            object0.optString("data", "").takeIf { it.isNotEmpty() }?.let {
                Base64.decode(it, Base64.NO_WRAP)
            }

        return UsbResult.Ok(Reply(data, object0.optString("text", "").takeIf { it.isNotEmpty() }))
    }

    /** A successful reply: bytes, text, or neither. */
    data class Reply(
        val data: ByteArray?,
        val text: String?,
    )
}
