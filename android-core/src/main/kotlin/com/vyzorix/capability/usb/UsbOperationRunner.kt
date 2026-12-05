package com.vyzorix.capability.usb

import android.util.Base64
import org.json.JSONObject

/**
 * Executes one named operation against [UsbOperations].
 *
 * This is the single place that turns the bridge's string arguments into typed
 * calls, so the owner service and any in-process caller behave identically. A new
 * operation is a `when` branch and an interface method, not a new Binder entry.
 */
object UsbOperationRunner {
    const val CLAIM = "claim"
    const val RELEASE = "release"
    const val CONTROL = "control"
    const val BULK = "bulk"
    const val INTERRUPT = "interrupt"
    const val DESCRIPTORS = "descriptors"

    fun run(
        operations: UsbOperations,
        name: String,
        op: String,
        argsJson: String,
    ): String {
        val args = runCatching { JSONObject(argsJson) }.getOrDefault(JSONObject())

        return when (op) {
            CLAIM ->
                unit(
                    operations.claim(
                        name,
                        args.optInt(ARG_INTERFACE, -1),
                        args.optBoolean(ARG_FORCE),
                    ),
                )

            RELEASE -> unit(operations.releaseInterface(name, args.optInt(ARG_INTERFACE, -1)))

            CONTROL ->
                bytes(
                    operations.control(
                        name,
                        UsbControlSpec(
                            requestType = args.optInt(ARG_REQUEST_TYPE),
                            request = args.optInt(ARG_REQUEST),
                            value = args.optInt(ARG_VALUE),
                            index = args.optInt(ARG_INDEX),
                            data = decode(args.optString(ARG_DATA)),
                            length = args.optInt(ARG_LENGTH),
                            timeoutMs = args.optInt(ARG_TIMEOUT, DEFAULT_TIMEOUT_MS),
                        ),
                    ),
                )

            BULK ->
                bytes(
                    operations.bulk(
                        name,
                        args.optInt(ARG_ENDPOINT),
                        decode(args.optString(ARG_DATA)),
                        args.optInt(ARG_LENGTH),
                        args.optInt(ARG_TIMEOUT, DEFAULT_TIMEOUT_MS),
                    ),
                )

            INTERRUPT ->
                bytes(
                    operations.interrupt(
                        name,
                        args.optInt(ARG_ENDPOINT),
                        decode(args.optString(ARG_DATA)),
                        args.optInt(ARG_LENGTH),
                        args.optInt(ARG_TIMEOUT, DEFAULT_TIMEOUT_MS),
                    ),
                )

            DESCRIPTORS -> text(operations.descriptors(name))

            else ->
                UsbEnvelope.error(
                    UsbError(UsbError.Kind.INVALID_ARGS, "unknown usb operation: $op"),
                )
        }
    }

    private fun unit(result: UsbResult<Unit>): String =
        when (result) {
            is UsbResult.Ok -> UsbEnvelope.unit()
            is UsbResult.Err -> UsbEnvelope.error(result.error)
        }

    private fun bytes(result: UsbResult<ByteArray>): String =
        when (result) {
            is UsbResult.Ok -> UsbEnvelope.bytes(result.value)
            is UsbResult.Err -> UsbEnvelope.error(result.error)
        }

    private fun text(result: UsbResult<String>): String =
        when (result) {
            is UsbResult.Ok -> UsbEnvelope.text(result.value)
            is UsbResult.Err -> UsbEnvelope.error(result.error)
        }

    private fun decode(base64: String): ByteArray =
        if (base64.isEmpty()) ByteArray(0) else Base64.decode(base64, Base64.NO_WRAP)

    const val ARG_INTERFACE = "interfaceId"
    const val ARG_FORCE = "force"
    const val ARG_REQUEST_TYPE = "requestType"
    const val ARG_REQUEST = "request"
    const val ARG_VALUE = "value"
    const val ARG_INDEX = "index"
    const val ARG_DATA = "data"
    const val ARG_LENGTH = "length"
    const val ARG_TIMEOUT = "timeoutMs"
    const val ARG_ENDPOINT = "endpoint"
    const val DEFAULT_TIMEOUT_MS = 1_000
}
