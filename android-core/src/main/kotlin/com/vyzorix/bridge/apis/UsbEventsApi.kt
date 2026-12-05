package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.capability.usb.UsbBroker
import org.json.JSONArray
import org.json.JSONObject

/**
 * The hot-plug log, read with a sequence cursor.
 *
 * `since` is the last sequence number the caller has seen; the reply carries every
 * event after it plus the current generation. A caller that stores the generation
 * and passes it next time misses nothing across reconnects, and one that passes 0
 * gets the whole (bounded) ring.
 *
 * Tags match `usb_state`: the event names physical hardware, so `data:hardware` and
 * `hw:usb` apply, and the classification is `op:read`.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_HARDWARE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_SIGNATURE,
        ApiTags.VISIBILITY_PRIVATE,
        ApiTags.HW_USB,
    ],
)
class UsbEventsApi(
    private val broker: UsbBroker,
) : ApiHandler {

    override fun handle(call: ApiCall): ApiOutcome {
        val since = call.args["since"]?.toLongOrNull() ?: 0L
        if (since < 0) {
            return ApiOutcome.fail("INVALID_ARGS", "since must be >= 0")
        }

        val events = JSONArray()
        for (event in broker.events(since)) {
            events.put(
                JSONObject()
                    .put("seq", event.seq)
                    .put("action", event.action)
                    .put("name", event.name)
                    .put("vendorId", event.vendorId)
                    .put("productId", event.productId)
                    .put("at", event.at),
            )
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("events", events)
                .put("count", events.length())
                .put("generation", broker.generation()),
        )
    }

    companion object {
        const val NAME = "usb_events"
    }
}
