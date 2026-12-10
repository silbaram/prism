package io.github.silbaram.prism.api.event

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import java.security.MessageDigest
import java.util.HexFormat

/** Object member order has no meaning in JSON. Array order and exact decimal values do. */
internal object EventPayload {
    val mapper = jacksonObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val canonical = mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)

    fun encode(event: ClientEvent): ByteArray = canonical.writeValueAsBytes(event)
    fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
