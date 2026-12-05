package com.vyzorix.connector.command

import com.vyzorix.capability.usb.UsbAccessPolicy
import com.vyzorix.capability.usb.UsbBrokerProvider
import com.vyzorix.capability.usb.UsbResult

/**
 * The cloud-initiated half of the USB pillar: `USB_ATTACH` / `USB_DETACH`.
 *
 * Both are gated by [UsbAccessPolicy.allowCloudAttach], which is false unless a
 * deployment opts in. The reasoning is in that object: the local bridge path is
 * the supported one, and a remote caller claiming a device descriptor is the most
 * dangerous thing the command plane can ask a phone to do.
 *
 * When enabled, `USB_ATTACH` opens the device and leaves it open — the fd is the
 * capability, and the container picks it up by calling `usb_attach` on the bridge,
 * which returns the same descriptor rather than opening a second one.
 */
class UsbAttachCommand {
    fun execute(args: String): CommandOutcome {
        if (!UsbAccessPolicy.allowCloudAttach) {
            return CommandOutcome.failed(
                "cloud usb attach is disabled on this device; attach locally over the bridge",
            )
        }

        val name =
            Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
                .find(args)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        if (name.isEmpty()) return CommandOutcome.failed("name is required")

        val broker =
            UsbBrokerProvider.get()
                ?: return CommandOutcome.failed("usb broker is not installed")

        return when (val result = broker.attach(name)) {
            is UsbResult.Ok -> CommandOutcome.ok("attached $name (fd ${result.value})")
            is UsbResult.Err -> CommandOutcome.failed(result.error.detail)
        }
    }
}

/** Releases a device claimed by [UsbAttachCommand]. Idempotent, like the broker. */
class UsbDetachCommand {
    fun execute(args: String): CommandOutcome {
        if (!UsbAccessPolicy.allowCloudAttach) {
            return CommandOutcome.failed(
                "cloud usb detach is disabled on this device; detach locally over the bridge",
            )
        }

        val name =
            Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
                .find(args)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        if (name.isEmpty()) return CommandOutcome.failed("name is required")

        val broker =
            UsbBrokerProvider.get()
                ?: return CommandOutcome.failed("usb broker is not installed")

        return when (val result = broker.detach(name)) {
            is UsbResult.Ok -> CommandOutcome.ok("detached $name")
            is UsbResult.Err -> CommandOutcome.failed(result.error.detail)
        }
    }
}
