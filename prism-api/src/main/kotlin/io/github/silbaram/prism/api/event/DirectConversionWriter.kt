package io.github.silbaram.prism.api.event

import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.common.rest.dto.event.Revenue
import io.github.silbaram.prism.infrastructure.analysis.observationId
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant

/** Validated, non-monetary DIRECT conversions. Return null before any write to request individual handling. */
@Component
class DirectConversionWriter(private val jdbc: JdbcTemplate) {
    private data class Exposure(
        val id: Long, val user: String, val experiment: String, val variant: String, val version: String,
        val goal: String?, val plan: Long?
    ) {
        fun matches(event: ClientEvent) = user == event.userId && experiment == event.experimentKey &&
            variant == event.variant && version == event.configVersion
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun write(events: List<ClientEvent>): List<EventResult>? {
        require(events.size in 2..DirectEventBatch.MAX_SIZE &&
            events.all { it.type == "conversion" && Revenue.FIELD !in it.extensions })
        val batch = DirectEventBatch(jdbc, events)
        if (batch.fresh.isEmpty()) return batch.results()
        val references = batch.fresh.map { requireNotNull(it.exposureEventId) }.distinct()
        val exposures = jdbc.query(
            """SELECT i.event_id, i.id, i.user_id, i.experiment_key, i.variant, r.config_version,
                      e.goal_event_name, a.experiment_id
               FROM log_impression i JOIN event_receipts r ON r.event_id = i.event_id
               LEFT JOIN experiments e ON e.experiment_key = i.experiment_key
               LEFT JOIN analysis_plans a ON a.experiment_id = e.id
               WHERE i.event_id IN (${references.joinToString { "?" }})""",
            { rs, _ ->
                rs.getString("event_id") to Exposure(rs.getLong("id"), rs.getString("user_id"),
                    rs.getString("experiment_key"), rs.getString("variant"), rs.getString("config_version"),
                    rs.getString("goal_event_name"), rs.getObject("experiment_id", Long::class.javaObjectType))
            }, *references.toTypedArray()
        ).toMap()
        val observations = mutableSetOf<String>()
        for (event in batch.fresh) {
            val exposure = exposures[event.exposureEventId] ?: return null
            if (!exposure.matches(event)) return null
            if (exposure.plan != null && exposure.goal == event.eventName) {
                observations.add(observationId(exposure.plan, event.userId))
            }
        }
        if (observations.isNotEmpty() && !lockPending(observations)) return null

        batch.reserve()
        jdbc.update("""INSERT INTO log_conversion
            (experiment_key,variant,user_id,impression_id,event_name,timestamp,event_id,refunded_minor) VALUES """ +
            batch.fresh.joinToString { "(?,?,?,?,?,?,?,0)" },
            *batch.fresh.flatMap { event ->
                listOf<Any?>(event.experimentKey, event.variant, event.userId, exposures.getValue(event.exposureEventId!!).id,
                    event.eventName, Timestamp.from(Instant.parse(event.timestamp)), event.eventId)
            }.toTypedArray())
        return batch.results()
    }

    // Same lock order as AnalysisFinalizer. Late events need the recorder's exact stored-time checks.
    private fun lockPending(ids: Set<String>): Boolean {
        val pending = jdbc.query(
            """SELECT finalized_at FROM analysis_observations
               WHERE id IN (${ids.joinToString { "?" }}) ORDER BY id FOR UPDATE""",
            { rs, _ -> rs.getTimestamp("finalized_at") == null }, *ids.toTypedArray())
        return pending.size == ids.size && pending.all { it }
    }
}
