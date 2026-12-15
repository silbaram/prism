package io.github.silbaram.prism.api.persistence

import io.github.silbaram.prism.api.conversion.application.port.out.ConversionExposure
import io.github.silbaram.prism.api.conversion.application.port.out.Impression
import io.github.silbaram.prism.api.conversion.application.port.out.LoadImpressionPort
import io.github.silbaram.prism.api.conversion.application.port.out.RecordConversionPort
import io.github.silbaram.prism.infrastructure.analysis.AnalysisRecorder
import io.github.silbaram.prism.infrastructure.analysis.ObservationWriter
import io.github.silbaram.prism.infrastructure.analysis.observationId
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ConversionLogEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ImpressionLogEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ConversionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.EventReceiptRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.ZoneOffset

@Component
@Transactional
class LogPersistenceAdapter(
    private val impressions: ImpressionLogRepository,
    private val conversions: ConversionLogRepository,
    private val receipts: EventReceiptRepository,
    private val analysis: AnalysisRecorder,
    private val observations: ObservationWriter,
    private val jdbc: JdbcTemplate
) : LoadImpressionPort, RecordConversionPort {
    @Transactional(readOnly = true)
    override fun loadLatestImpression(userId: String, experimentKey: String): Impression? =
        impressions.findFirstByUserIdAndExperimentKeyOrderByIdDesc(userId, experimentKey)
            ?.toImpression()

    @Transactional(readOnly = true)
    override fun loadLatestOccurredImpression(userId: String, experimentKey: String): Impression? =
        impressions.findFirstByUserIdAndExperimentKeyOrderByTimestampDescEventIdDescIdDesc(userId, experimentKey)
            ?.toImpression()

    @Transactional(readOnly = true)
    override fun loadConversionExposure(
        id: Long?, userId: String, experimentKey: String, eventName: String
    ): ConversionExposure? {
        // Keep paused and ended experiments attributable. Only goal events need an observation lock.
        val query = """
            SELECT i.id, i.variant, a.experiment_id
            FROM log_impression i
            LEFT JOIN experiments e ON e.experiment_key = i.experiment_key AND e.goal_event_name = ?
            LEFT JOIN analysis_plans a ON a.experiment_id = e.id
            WHERE i.user_id = ? AND i.experiment_key = ?
        """
        val suffix = if (id == null) " ORDER BY i.id DESC LIMIT 1" else " AND i.id = ?"
        return jdbc.query(query + suffix, { rs, _ ->
            val plan = rs.getObject("experiment_id", Long::class.javaObjectType)
            ConversionExposure(rs.getLong("id"), rs.getString("variant"), plan?.let { observationId(it, userId) })
        }, *listOfNotNull<Any>(eventName, userId, experimentKey, id).toTypedArray()).singleOrNull()
    }

    private fun ImpressionLogEntity.toImpression() = Impression(requireNotNull(id), variant, eventId,
        eventId?.let { receipts.findById(it).orElse(null)?.configVersion }, timestamp.toInstant(ZoneOffset.UTC))

    override fun recordConversion(experimentKey: String, userId: String, eventName: String, impression: ConversionExposure) {
        val event = ConversionLogEntity(experimentKey = experimentKey, variant = impression.variantName,
            userId = userId, eventName = eventName, impressionId = impression.id)
        if (impression.observationId != null && !observations.lockPending(setOf(impression.observationId))) {
            // Late events must use the exact stored timestamp to check the finalized window.
            analysis.conversion(conversions.saveAndFlush(event))
            return
        }
        jdbc.update("""INSERT INTO log_conversion
            (experiment_key,variant,user_id,impression_id,event_name,timestamp,refunded_minor)
            VALUES (?,?,?,?,?,?,0)""", experimentKey, impression.variantName, userId, impression.id, eventName,
            Timestamp.from(event.timestamp.toInstant(ZoneOffset.UTC)))
    }
}
