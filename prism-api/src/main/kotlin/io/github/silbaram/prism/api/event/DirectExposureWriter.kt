package io.github.silbaram.prism.api.event

import io.github.silbaram.prism.api.persistence.WINDOW_COLUMNS
import io.github.silbaram.prism.api.persistence.analysisWindow
import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.common.rest.dto.event.EventStatus
import io.github.silbaram.prism.core.model.AnalysisWindow
import io.github.silbaram.prism.infrastructure.analysis.newObservation
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.EventReceiptRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Validated DIRECT exposures. A conflicting first observation rolls back the entire batch. */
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
        val experiments = jdbc.query(
            """SELECT e.experiment_key, $WINDOW_COLUMNS FROM experiments e
               LEFT JOIN analysis_plans a ON a.experiment_id = e.id
               WHERE e.experiment_key IN (${keys.joinToString { "?" }})""",
            { rs, _ -> rs.getString("experiment_key") to rs.analysisWindow() }, *keys.toTypedArray()
        ).toMap()
        if (!experiments.keys.containsAll(keys)) return null
        // Segment validation, baseline cutoffs and repeated identities use the single-event path.
        val planned = events.filter { experiments[it.experimentKey] != null }
        if (planned.any { it.analysis != null } ||
            planned.distinctBy { it.experimentKey to it.userId }.size != planned.size) return null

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
            val enrolled = fresh.filter { experiments[it.experimentKey] != null }
            if (enrolled.isNotEmpty()) enroll(enrolled, experiments)
        }
        return events.map { event ->
            val id = event.eventId
            previous[id]?.let { EventPayload.replay(id, it, hashes.getValue(id)) }
                ?: EventResult(id, EventStatus.ACCEPTED)
        }
    }

    private fun enroll(events: List<ClientEvent>, experiments: Map<String, AnalysisWindow?>) {
        // Use the database's generated IDs and exact stored timestamps, including sub-microsecond inputs.
        val rows = jdbc.query(
            """SELECT id,experiment_key,user_id,variant,timestamp FROM log_impression
               WHERE event_id IN (${events.joinToString { "?" }})""",
            { rs, _ ->
                val window = requireNotNull(experiments[rs.getString("experiment_key")])
                window.newObservation(rs.getLong("id"), rs.getString("user_id"), rs.getString("variant"),
                    LocalDateTime.ofInstant(rs.getTimestamp("timestamp").toInstant(), ZoneOffset.UTC))
            }, *events.map { it.eventId }.toTypedArray())
        check(rows.size == events.size)
        // Never overwrite an earlier observation. The unique key detects concurrent and previous visits.
        jdbc.update("""INSERT INTO analysis_observations
            (id,experiment_id,user_id,variant,exposure_id,exposed_at,outcome_ends_at,matures_at,
             segments_json,invalid_reason,finalization_attempts) VALUES """ +
            rows.joinToString { "(?,?,?,?,?,?,?,?,?,?,0)" },
            *rows.flatMap { row ->
                listOf<Any?>(row.id, row.experimentId, row.userId, row.variant, row.exposureId,
                    Timestamp.from(row.exposedAt.toInstant(ZoneOffset.UTC)),
                    Timestamp.from(row.outcomeEndsAt.toInstant(ZoneOffset.UTC)),
                    Timestamp.from(row.maturesAt.toInstant(ZoneOffset.UTC)), row.segmentsJson, row.invalidReason)
            }.toTypedArray())
    }
}
