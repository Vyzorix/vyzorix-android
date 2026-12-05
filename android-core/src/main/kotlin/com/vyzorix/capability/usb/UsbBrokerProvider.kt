package com.vyzorix.capability.usb

/**
 * The process-wide [UsbBroker], published by the service that owns it.
 *
 * The broker owns open descriptors, so there must be exactly one: a second broker
 * built elsewhere would open the same device again and hand out a second fd that
 * the first one cannot revoke. The service builds it and installs it here; the
 * cloud-connector's command executors read it rather than constructing their own.
 */
object UsbBrokerProvider {
    @Volatile
    private var installed: UsbBroker? = null

    fun install(broker: UsbBroker?) {
        installed = broker
    }

    fun get(): UsbBroker? = installed
}

/**
 * Whether a command arriving over the cloud may claim a USB device.
 *
 * **Off by default, deliberately.** `USB_ATTACH` is critical-tier on the server
 * (confirmation + MFA), and a remote caller asking the phone to hand a raw device
 * descriptor to a container is the most dangerous operation the device plane has.
 * The supported path is local: the container asks the bridge itself, under the
 * session token it was given at PTY open. Turning this on is an explicit
 * deployment decision, not a default.
 */
object UsbAccessPolicy {
    @Volatile
    var allowCloudAttach: Boolean = false
}
