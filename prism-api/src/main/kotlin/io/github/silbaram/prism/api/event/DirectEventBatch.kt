package io.github.silbaram.prism.api.event

import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.common.rest.dto.event.EventStatus
import org.springframework.jdbc.core.JdbcTemplate

/** Shared receipt checks for a single DIRECT transaction. A racing insert rolls back all its writes. */
internal class DirectEventBatch(private val jdbc: JdbcTemplate, private val events: List<ClientEvent>) {
    companion object {
        const val MAX_SIZE = 100
    }

    private val previous = jdbc.query(
        "SELECT event_id, payload_hash FROM event_receipts WHERE event_id IN (${events.joinToString { "?" }})",
        { rs, _ -> rs.getString("event_id") to rs.getString("payload_hash") },
        *events.map { it.eventId }.toTypedArray()
    ).toMap()
    private val hashes = events.associate { it.eventId to EventPayload.sha256(EventPayload.encode(it)) }
    val fresh = events.filterNot { it.eventId in previous }

    fun reserve() {
        jdbc.update("INSERT INTO event_receipts (event_id,payload_hash,config_version) VALUES " +
            fresh.joinToString { "(?,?,?)" },
            *fresh.flatMap { listOf(it.eventId, hashes.getValue(it.eventId), it.configVersion) }.toTypedArray())
    }

    fun results() = events.map { event ->
        val id = event.eventId
        previous[id]?.let { EventPayload.replay(id, it, hashes.getValue(id)) }
            ?: EventResult(id, EventStatus.ACCEPTED)
    }
}
