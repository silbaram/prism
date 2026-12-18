package io.github.silbaram.prism.common.rest.dto.event

import java.util.Currency
import java.util.UUID

/** A single charged order or a reversal against that order. Never use floating-point amounts. */
data class Revenue @JvmOverloads constructor(
    val amountMinor: Long,
    val currency: String,
    val purchaseEventId: String? = null,
    val itemCount: Int? = null
) {
    fun validate() {
        require(amountMinor in 1..999_999_999_999_999L) { "Invalid revenue amountMinor" }
        require(currency.length == 3 && Currency.getInstance(currency).defaultFractionDigits >= 0) { "Invalid currency" }
        require(itemCount == null || (itemCount > 0 && purchaseEventId == null)) { "Only a purchase may include a positive itemCount" }
        purchaseEventId?.let { require(UUID.fromString(it).toString() == it) { "Invalid purchase event ID" } }
    }

    fun metadata(): Map<String, Any> = buildMap {
        put("amountMinor", amountMinor)
        put("currency", currency)
        itemCount?.let { put("itemCount", it) }
        purchaseEventId?.let { put("purchaseEventId", it) }
    }

    companion object {
        const val FIELD = "revenue"
        fun parse(event: ClientEvent): Revenue? {
            if (FIELD !in event.extensions) return null
            val fields = event.extensions[FIELD] as? Map<*, *> ?: throw IllegalArgumentException("Invalid revenue")
            require(fields.keys.all { it in setOf("amountMinor", "currency", "purchaseEventId", "itemCount") }) { "Unknown revenue field" }
            val minor = fields["amountMinor"]
            require(minor is Int || minor is Long) { "amountMinor must be an integer" }
            val currency = fields["currency"] as? String ?: throw IllegalArgumentException("Missing currency")
            val purchase = fields["purchaseEventId"] as? String
            require("purchaseEventId" !in fields || purchase != null) { "Invalid purchaseEventId" }
            require(event.type == "conversion" && purchase != event.eventId && purchase != event.exposureEventId) {
                "Revenue must reference a distinct purchase and exposure"
            }
            val count = fields["itemCount"]
            require("itemCount" !in fields || count is Int || (count is Long && count in 1..Int.MAX_VALUE.toLong())) {
                "itemCount must be a positive 32-bit integer"
            }
            return Revenue((minor as Number).toLong(), currency, purchase, (count as? Number)?.toInt()).also { it.validate() }
        }
    }
}
