package io.github.silbaram.prism.api.event

import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.common.rest.dto.event.EventStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.EventReceiptRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant

/** Only validated DIRECT exposures without an analysis plan can skip per-row observation handling. */
@Component
class DirectExposureWriter(private val jdbc: JdbcTemplate, private val receipts: EventReceiptRepository) {
    companion object {
        const val MAX_BATCH_SIZE = 100
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun write(events: List<ClientEvent>): List<EventResult>? {
        require(events.size in 2..MAX_BATCH_SIZE && events.all { it.type == "exposure" })
        val keys = events.map { it.experimentKey }.distinct()
        // Buffered events can arrive after an experiment ends. Match the single-event lookup.
        val eligible = jdbc.queryForList(
            """SELECT e.experiment_key FROM experiments e
               WHERE e.experiment_key IN (${keys.joinToString { "?" }})
               AND NOT EXISTS (SELECT 1 FROM analysis_plans a WHERE a.experiment_id = e.id)""",
            String::class.java, *keys.toTypedArray()
        )
        if (!eligible.containsAll(keys)) return null

        val previous = receipts.findAllById(events.map { it.eventId }).associate { it.eventId to it.payloadHash }
        val fresh = events.filterNot { it.eventId in previous }
        val hashes = events.associate { it.eventId to EventPayload.sha256(EventPayload.encode(it)) }
        if (fresh.isNotEmpty()) {
            // Reserve the global IDs first. A competing insert rolls back both statements.
            jdbc.update("INSERT INTO event_receipts (event_id,payload_hash,config_version) VALUES " +
                fresh.joinToString { "(?,?,?)" },
                *fresh.flatMap { listOf(it.eventId, hashes.getValue(it.eventId), it.configVersion) }.toTypedArray())
            jdbc.update("INSERT INTO log_impression (experiment_key,variant,user_id,timestamp,event_id) VALUES " +
                fresh.joinToString { "(?,?,?,?,?)" },
                *fresh.flatMap { listOf(it.experimentKey, it.variant, it.userId, Timestamp.from(Instant.parse(it.timestamp)), it.eventId) }
                    .toTypedArray())
        }
        return events.map { event ->
            val id = event.eventId
            previous[id]?.let { EventPayload.replay(id, it, hashes.getValue(id)) }
                ?: EventResult(id, EventStatus.ACCEPTED)
        }
    }
}
