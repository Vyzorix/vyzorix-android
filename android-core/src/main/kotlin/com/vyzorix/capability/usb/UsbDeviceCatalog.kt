package com.vyzorix.capability.usb

/**
 * Friendly names for the USB devices a phone actually sees.
 *
 * `UsbManager` gives a vendor and product id and, for most cheap boards, empty
 * strings — a user staring at `1a86:7523` learns nothing. This maps the ids that
 * matter to a label, and says which kernel driver is likely to have claimed the
 * interface, because that is what decides whether `claimInterface` will fail.
 *
 * Two levels, because the two facts live at different granularity:
 *
 *  - **Products** carry the exact model where it is worth naming (`FT2232`, not
 *    just `FTDI`), and are checked first.
 *  - **Vendors** are the fallback: an unknown product from a known vendor still
 *    gets the vendor's family name and driver.
 *
 * An id in neither table gets a hex string rather than a guess, because a wrong
 * name is worse than no name. The tables are deliberately explicit and small
 * enough to audit; adding a device is one line, and a wrong driver here is only a
 * label — the open either works or reports the platform's failure.
 */
object UsbDeviceCatalog {
    /** A USB product id is the low 16 bits of the packed vendor:product key. */
    private const val PRODUCT_ID_MASK = 0xFFFFL

    /** One recognised device family. */
    data class Entry(
        val vendor: String,
        val product: String,
        /** The kernel driver that usually binds this device on Android. */
        val kernelDriver: String,
    )

    private fun key(
        vendorId: Int,
        productId: Int,
    ): Long = (vendorId.toLong() shl 16) or (productId.toLong() and PRODUCT_ID_MASK)

    /**
     * Exact models. Checked before [vendors].
     *
     * Only ids that identify the model unambiguously are here; anything the vendor
     * reuses across products stays at vendor level.
     */
    private val products: Map<Long, Entry> =
        mapOf(
            // --- USB-serial bridges: the exact chip changes the driver ---
            key(0x0403, 0x6001) to Entry("FTDI", "FT232R USB UART", "ftdi_sio"),
            key(0x0403, 0x6010) to Entry("FTDI", "FT2232 dual UART", "ftdi_sio"),
            key(0x0403, 0x6011) to Entry("FTDI", "FT4232 quad UART", "ftdi_sio"),
            key(0x0403, 0x6014) to Entry("FTDI", "FT232H high-speed UART", "ftdi_sio"),
            key(0x0403, 0x6015) to Entry("FTDI", "FT231X USB UART", "ftdi_sio"),
            key(0x1A86, 0x7523) to Entry("QinHeng", "CH340 USB serial", "ch341"),
            key(0x1A86, 0x5523) to Entry("QinHeng", "CH341A USB serial", "ch341"),
            key(0x1A86, 0x55D3) to Entry("QinHeng", "CH343 USB serial", "ch343"),
            key(0x1A86, 0x55D4) to Entry("QinHeng", "CH9102 USB serial", "ch343"),
            key(0x10C4, 0xEA60) to Entry("Silicon Labs", "CP2102 USB UART", "cp210x"),
            key(0x10C4, 0xEA70) to Entry("Silicon Labs", "CP2105 dual UART", "cp210x"),
            key(0x10C4, 0xEA71) to Entry("Silicon Labs", "CP2108 quad UART", "cp210x"),
            // --- Dev boards whose PID names the board ---
            key(0x2E8A, 0x000A) to Entry("Raspberry Pi", "Pico", "cdc_acm"),
            key(0x2E8A, 0x000F) to Entry("Raspberry Pi", "Pico 2", "cdc_acm"),
            key(0x2E8A, 0x000C) to Entry("Raspberry Pi", "Debug Probe", "cdc_acm"),
            key(0x2341, 0x0043) to Entry("Arduino", "Uno", "cdc_acm"),
            key(0x2341, 0x0010) to Entry("Arduino", "Mega 2560", "cdc_acm"),
            key(0x2341, 0x8036) to Entry("Arduino", "Leonardo", "cdc_acm"),
            key(0x0483, 0x3748) to Entry("STMicroelectronics", "ST-Link V2", "usbfs"),
            key(0x0483, 0x374B) to Entry("STMicroelectronics", "ST-Link V2-1", "usbfs"),
            key(0x0483, 0xDF11) to Entry("STMicroelectronics", "STM32 DFU bootloader", "usbfs"),
            key(0x1915, 0x520F) to Entry("Nordic", "nRF52840 Dongle", "cdc_acm"),
            // --- Android devices: ADB and fastboot are the interesting modes ---
            key(0x18D1, 0x4EE7) to Entry("Google", "Pixel/Nexus (ADB)", "usbfs"),
            key(0x18D1, 0x4EE0) to Entry("Google", "Pixel/Nexus (fastboot)", "usbfs"),
            key(0x04E8, 0x6860) to Entry("Samsung", "Galaxy (ADB)", "usbfs"),
            key(0x04E8, 0x685D) to Entry("Samsung", "Galaxy (MTP)", "usbfs"),
            // --- Hubs and network: the class, not the model, is what matters ---
            key(0x05E3, 0x0608) to Entry("Genesys Logic", "USB 2.0 hub", "hub"),
            key(0x0BDA, 0x8153) to Entry("Realtek", "RTL8153 Gigabit Ethernet", "r8152"),
        )

    /**
     * Vendors. Used when the product id is unknown or not worth naming.
     *
     * Grouped by what a phone user is likely to plug in: serial bridges, dev
     * boards, phones, storage, network, HID, smartcards and hubs.
     */
    private val vendors: Map<Int, Entry> =
        mapOf(
            // --- USB-serial bridges ---
            0x0403 to Entry("FTDI", "FTDI USB serial", "ftdi_sio"),
            0x1A86 to Entry("QinHeng", "CH34x/CH91xx USB serial", "ch341"),
            0x10C4 to Entry("Silicon Labs", "CP210x USB serial", "cp210x"),
            0x067B to Entry("Prolific", "PL2303 USB serial", "pl2303"),
            // --- Dev boards and debug probes ---
            0x303A to Entry("Espressif", "ESP32-S2/S3/C3 native USB", "cdc_acm"),
            0x2341 to Entry("Arduino", "Arduino board", "cdc_acm"),
            0x2E8A to Entry("Raspberry Pi", "Pico / RP2040", "cdc_acm"),
            0x0483 to Entry("STMicroelectronics", "STM32 / ST-Link", "cdc_acm"),
            0x1915 to Entry("Nordic", "nRF52", "cdc_acm"),
            0x1366 to Entry("SEGGER", "J-Link debug probe", "usbfs"),
            0x03EB to Entry("Microchip", "Atmel EDBG / SAM", "usbfs"),
            0x239A to Entry("Adafruit", "Adafruit board", "cdc_acm"),
            0x1B4F to Entry("SparkFun", "SparkFun board", "cdc_acm"),
            0x16C0 to Entry("PJRC", "Teensy", "cdc_acm"),
            0x1209 to Entry("pid.codes", "open-hardware device", "cdc_acm"),
            0x04D8 to Entry("Microchip", "PIC / CDC device", "cdc_acm"),
            0x1546 to Entry("u-blox", "GNSS receiver", "cdc_acm"),
            // --- Phones and tablets ---
            0x18D1 to Entry("Google", "Android device", "usbfs"),
            0x04E8 to Entry("Samsung", "Android device", "usbfs"),
            0x2717 to Entry("Xiaomi", "Android device", "usbfs"),
            0x12D1 to Entry("Huawei", "Android device", "usbfs"),
            0x0BB4 to Entry("HTC", "Android device", "usbfs"),
            0x22B8 to Entry("Motorola", "Android device", "usbfs"),
            0x1004 to Entry("LG", "Android device", "usbfs"),
            0x0FCE to Entry("Sony", "Android device", "usbfs"),
            0x2A70 to Entry("OnePlus", "Android device", "usbfs"),
            0x22D9 to Entry("OPPO", "Android device", "usbfs"),
            0x05AC to Entry("Apple", "iPhone/iPad", "usbmuxd"),
            // --- Storage ---
            0x0781 to Entry("SanDisk", "USB storage", "usb_storage"),
            0x0951 to Entry("Kingston", "USB storage", "usb_storage"),
            0x0930 to Entry("Toshiba", "USB storage", "usb_storage"),
            0x1058 to Entry("Western Digital", "USB storage", "usb_storage"),
            0x0BC2 to Entry("Seagate", "USB storage", "usb_storage"),
            0x090C to Entry("Silicon Motion", "USB storage", "usb_storage"),
            // --- Network adapters ---
            0x0BDA to Entry("Realtek", "USB Ethernet / WiFi", "r8152"),
            0x148F to Entry("Ralink", "USB WiFi", "rt2800usb"),
            0x0CF3 to Entry("Qualcomm Atheros", "USB WiFi", "ath9k_htc"),
            0x0E8D to Entry("MediaTek", "USB WiFi", "mt76x0u"),
            // --- HID, security keys, smartcards ---
            0x046D to Entry("Logitech", "HID device", "usbhid"),
            0x1050 to Entry("Yubico", "YubiKey", "usbhid"),
            0x096E to Entry("Feitian", "security key", "usbhid"),
            0x072F to Entry("ACS", "smartcard reader", "usbfs"),
            0x1FC9 to Entry("NXP", "NXP device", "usbfs"),
            // --- Hubs and root hubs ---
            0x05E3 to Entry("Genesys Logic", "USB hub", "hub"),
            0x2109 to Entry("VIA Labs", "USB hub", "hub"),
            0x0424 to Entry("Microchip", "USB hub", "hub"),
            0x1D6B to Entry("Linux Foundation", "root hub", "hub"),
        )

    /**
     * The entry for a device: exact model first, then its vendor.
     *
     * Passing [productId] as 0 asks for the vendor's entry only.
     */
    fun lookup(
        vendorId: Int,
        productId: Int = 0,
    ): Entry? = products[key(vendorId, productId)] ?: vendors[vendorId]

    /**
     * A label for a device.
     *
     * Prefers what the device reports about itself (a product string is the most
     * specific fact available), then the catalog, then the raw ids. Never empty.
     */
    fun label(
        vendorId: Int,
        productId: Int,
        productName: String,
        manufacturerName: String,
    ): String {
        if (productName.isNotBlank()) return productName
        lookup(vendorId, productId)?.let { return it.product }
        if (manufacturerName.isNotBlank()) return "$manufacturerName device"

        return "%04x:%04x".format(vendorId, productId)
    }

    /**
     * The kernel driver expected to hold this device's interface, or null.
     *
     * A CDC-ACM device (`deviceClass` 2, or interface class 2/10) is bound by
     * `cdc_acm` the moment it enumerates, and an unrooted app cannot detach it —
     * so `claimInterface` fails. Reporting the expectation up front turns a
     * confusing open failure into a fact the caller can act on.
     *
     * The class wins over the table: a device that declares CDC is bound by
     * `cdc_acm` whatever its vendor says.
     */
    fun expectedKernelDriver(
        vendorId: Int,
        deviceClass: Int,
        interfaceClasses: List<Int> = emptyList(),
        productId: Int = 0,
    ): String? {
        if (deviceClass == CLASS_COMMUNICATIONS) return "cdc_acm"
        if (interfaceClasses.any { it == CLASS_COMMUNICATIONS || it == CLASS_CDC_DATA }) {
            return "cdc_acm"
        }
        if (deviceClass == CLASS_MASS_STORAGE) return "usb_storage"
        if (deviceClass == CLASS_HID) return "usbhid"
        if (deviceClass == CLASS_HUB) return "hub"

        return lookup(vendorId, productId)?.kernelDriver
    }

    /** USB-IF base classes that decide the driver on their own. */
    const val CLASS_COMMUNICATIONS = 2
    const val CLASS_HID = 3
    const val CLASS_MASS_STORAGE = 8
    const val CLASS_CDC_DATA = 10
    const val CLASS_HUB = 9
}
