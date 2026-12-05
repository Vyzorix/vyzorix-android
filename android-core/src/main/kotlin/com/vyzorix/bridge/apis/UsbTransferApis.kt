package com.vyzorix.bridge.apis

import android.util.Base64
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.capability.usb.UsbBroker
import com.vyzorix.capability.usb.UsbControlSpec
import com.vyzorix.capability.usb.UsbError
import com.vyzorix.capability.usb.UsbResult
import org.json.JSONObject

/*
 * The transfer APIs: claim an interface, then move bytes.
 *
 * They exist so a container driver does not have to own the fd to talk to a
 * device. The fd route stays for userspace stacks (libusb), but a supervisor that
 * just wants to send a control request or read a bulk endpoint should not have to
 * build a libusb driver to do it — and doing it here means every transfer is
 * serialised per device and audited by the same permission gate as everything else.
 *
 * Every one carries `hw:usb` + `data:hardware` + `protection:signature`; the
 * transfer ones are `op:write` because they put bytes on the wire.
 */

/** Shared argument parsing and result shaping. */
private object UsbArgs {
    fun fail(
        kind: String,
        detail: String,
    ): ApiOutcome = ApiOutcome.fail(kind, detail)

    fun name(call: ApiCall): String? = call.args["name"]?.trim()?.takeIf { it.isNotEmpty() }

    fun int(
        call: ApiCall,
        key: String,
        default: Int? = null,
    ): Int? = call.args[key]?.let { it.toIntOrNull() ?: return null } ?: default

    fun bytes(
        call: ApiCall,
        key: String = "data",
    ): ByteArray {
        val raw = call.args[key] ?: return ByteArray(0)

        return runCatching { Base64.decode(raw, Base64.NO_WRAP) }.getOrDefault(ByteArray(0))
    }

    fun <T> reply(result: UsbResult<T>): ApiOutcome =
        when (result) {
            is UsbResult.Ok -> ApiOutcome.ok(JSONObject().put("ok", true))
            is UsbResult.Err -> error(result.error)
        }

    fun error(error: UsbError): ApiOutcome = ApiOutcome.fail(error.kind.name, error.detail)

    fun data(bytes: ByteArray): ApiOutcome =
        ApiOutcome.ok(
            JSONObject()
                .put("ok", true)
                .put("length", bytes.size)
                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)),
        )
}

@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbClaimApi(
    private val broker: UsbBroker,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val name = UsbArgs.name(call) ?: return UsbArgs.fail("INVALID_ARGS", "name is required")
        val interfaceId =
            UsbArgs.int(call, "interfaceId")
                ?: return UsbArgs.fail("INVALID_ARGS", "interfaceId is required")
        val force = call.args["force"] == "true"

        return UsbArgs.reply(broker.claim(name, interfaceId, force))
    }

    companion object {
        const val NAME = "usb_claim"
    }
}

@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbReleaseApi(
    private val broker: UsbBroker,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val name = UsbArgs.name(call) ?: return UsbArgs.fail("INVALID_ARGS", "name is required")
        val interfaceId =
            UsbArgs.int(call, "interfaceId")
                ?: return UsbArgs.fail("INVALID_ARGS", "interfaceId is required")

        return UsbArgs.reply(broker.releaseInterface(name, interfaceId))
    }

    companion object {
        const val NAME = "usb_release"
    }
}

@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbControlTransferApi(
    private val broker: UsbBroker,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val name = UsbArgs.name(call) ?: return UsbArgs.fail("INVALID_ARGS", "name is required")
        val requestType =
            UsbArgs.int(call, "requestType")
                ?: return UsbArgs.fail("INVALID_ARGS", "requestType is required")
        val request =
            UsbArgs.int(call, "request")
                ?: return UsbArgs.fail("INVALID_ARGS", "request is required")
        val value =
            UsbArgs.int(call, "value", 0)
                ?: return UsbArgs.fail("INVALID_ARGS", "value must be an integer")
        val index =
            UsbArgs.int(call, "index", 0)
                ?: return UsbArgs.fail("INVALID_ARGS", "index must be an integer")
        val length =
            UsbArgs.int(call, "length", 0)
                ?: return UsbArgs.fail("INVALID_ARGS", "length must be an integer")
        val timeout =
            UsbArgs.int(call, "timeoutMs", 1_000)
                ?: return UsbArgs.fail("INVALID_ARGS", "timeoutMs must be an integer")

        val spec =
            UsbControlSpec(
                requestType = requestType,
                request = request,
                value = value,
                index = index,
                data = UsbArgs.bytes(call),
                length = length,
                timeoutMs = timeout,
            )

        return when (val result = broker.control(name, spec)) {
            is UsbResult.Ok -> UsbArgs.data(result.value)
            is UsbResult.Err -> UsbArgs.error(result.error)
        }
    }

    companion object {
        const val NAME = "usb_control_transfer"
    }
}

@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbBulkApi(
    private val broker: UsbBroker,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome = transfer(call, interrupt = false)

    private fun transfer(
        call: ApiCall,
        interrupt: Boolean,
    ): ApiOutcome {
        val name = UsbArgs.name(call) ?: return UsbArgs.fail("INVALID_ARGS", "name is required")
        val endpoint =
            UsbArgs.int(call, "endpoint")
                ?: return UsbArgs.fail("INVALID_ARGS", "endpoint is required")
        val length =
            UsbArgs.int(call, "length", 0)
                ?: return UsbArgs.fail("INVALID_ARGS", "length must be an integer")
        val timeout =
            UsbArgs.int(call, "timeoutMs", 1_000)
                ?: return UsbArgs.fail("INVALID_ARGS", "timeoutMs must be an integer")
        val data = UsbArgs.bytes(call)

        val result =
            if (interrupt) {
                broker.interrupt(name, endpoint, data, length, timeout)
            } else {
                broker.bulk(name, endpoint, data, length, timeout)
            }

        return when (result) {
            is UsbResult.Ok -> UsbArgs.data(result.value)
            is UsbResult.Err -> UsbArgs.error(result.error)
        }
    }

    companion object {
        const val NAME = "usb_bulk"
    }
}

@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbInterruptApi(
    private val broker: UsbBroker,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val name = UsbArgs.name(call) ?: return UsbArgs.fail("INVALID_ARGS", "name is required")
        val endpoint =
            UsbArgs.int(call, "endpoint")
                ?: return UsbArgs.fail("INVALID_ARGS", "endpoint is required")
        val length =
            UsbArgs.int(call, "length", 0)
                ?: return UsbArgs.fail("INVALID_ARGS", "length must be an integer")
        val timeout =
            UsbArgs.int(call, "timeoutMs", 1_000)
                ?: return UsbArgs.fail("INVALID_ARGS", "timeoutMs must be an integer")

        val result = broker.interrupt(name, endpoint, UsbArgs.bytes(call), length, timeout)
        return when (result) {
            is UsbResult.Ok -> UsbArgs.data(result.value)
            is UsbResult.Err -> UsbArgs.error(result.error)
        }
    }

    companion object {
        const val NAME = "usb_interrupt"
    }
}

@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbDescriptorsApi(
    private val broker: UsbBroker,
) : ApiHandler {
    override fun handle(call: ApiCall): ApiOutcome {
        val name = UsbArgs.name(call) ?: return UsbArgs.fail("INVALID_ARGS", "name is required")

        return when (val result = broker.descriptors(name)) {
            is UsbResult.Ok -> ApiOutcome.ok(JSONObject(result.value))
            is UsbResult.Err -> UsbArgs.error(result.error)
        }
    }

    companion object {
        const val NAME = "usb_descriptors"
    }
}
