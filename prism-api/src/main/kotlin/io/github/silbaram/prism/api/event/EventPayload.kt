package io.github.silbaram.prism.api.event

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.common.rest.dto.event.EventStatus
import io.github.silbaram.prism.common.rest.dto.event.Revenue
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat

/** Object member order has no meaning in JSON. Array order and exact decimal values do. */
internal object EventPayload {
    val mapper = jacksonObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val canonical = mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)

    fun replay(id: String, storedHash: String, submittedHash: String) =
        if (storedHash == submittedHash) EventResult(id, EventStatus.DUPLICATE)
        else EventResult(id, EventStatus.REJECTED, "Event ID already used with a different payload")

    fun encode(event: ClientEvent): ByteArray {
        // SDK and ledger deliveries of the same purchase/refund must reserve the same ID.
        // Normalize the instant without rounding away a different fractional timestamp.
        val normalized = if (Revenue.FIELD in event.extensions)
            event.copy(timestamp = Instant.parse(event.timestamp).toString()) else event
        return canonical.writeValueAsBytes(normalized)
    }
    fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
