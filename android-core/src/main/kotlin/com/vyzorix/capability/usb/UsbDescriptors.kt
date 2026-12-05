package com.vyzorix.capability.usb

import android.hardware.usb.UsbDevice
import org.json.JSONArray
import org.json.JSONObject

/**
 * The device's configuration tree as JSON.
 *
 * Callers need the endpoint addresses and transfer types before they can send
 * anything — a bulk read has to name an address, and guessing it is how a driver
 * writes to the wrong endpoint. Android exposes the parsed tree (no raw descriptor
 * bytes unrooted), which is what this serialises.
 */
object UsbDescriptors {
    fun json(device: UsbDevice): String {
        val configurations = JSONArray()

        for (configurationIndex in 0 until device.configurationCount) {
            val configuration = device.getConfiguration(configurationIndex)
            val interfaces = JSONArray()

            for (interfaceIndex in 0 until configuration.interfaceCount) {
                val iface = configuration.getInterface(interfaceIndex)
                val endpoints = JSONArray()

                for (endpointIndex in 0 until iface.endpointCount) {
                    val endpoint = iface.getEndpoint(endpointIndex)
                    endpoints.put(
                        JSONObject()
                            .put("address", endpoint.address)
                            // 0 control, 1 isochronous, 2 bulk, 3 interrupt.
                            .put("type", endpoint.type)
                            .put("direction", endpoint.direction)
                            .put("maxPacketSize", endpoint.maxPacketSize)
                            .put("interval", endpoint.interval),
                    )
                }

                interfaces.put(
                    JSONObject()
                        .put("id", iface.id)
                        .put("alternateSetting", iface.alternateSetting)
                        .put("interfaceClass", iface.interfaceClass)
                        .put("interfaceSubclass", iface.interfaceSubclass)
                        .put("interfaceProtocol", iface.interfaceProtocol)
                        .put("endpoints", endpoints),
                )
            }

            configurations.put(
                JSONObject()
                    .put("id", configuration.id)
                    .put("interfaces", interfaces),
            )
        }

        return JSONObject()
            .put("name", device.deviceName)
            .put("vendorId", device.vendorId)
            .put("productId", device.productId)
            .put("deviceClass", device.deviceClass)
            .put("deviceSubclass", device.deviceSubclass)
            .put("deviceProtocol", device.deviceProtocol)
            .put("manufacturer", device.manufacturerName.orEmpty())
            .put("product", device.productName.orEmpty())
            .put("serial", runCatching { device.serialNumber.orEmpty() }.getOrDefault(""))
            .put("configurations", configurations)
            .toString()
    }
}
