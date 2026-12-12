package io.github.silbaram.prism.api.persistence

import io.github.silbaram.prism.api.conversion.application.port.out.Impression
import io.github.silbaram.prism.api.conversion.application.port.out.LoadImpressionPort
import io.github.silbaram.prism.api.conversion.application.port.out.RecordConversionPort
import io.github.silbaram.prism.api.traffic.application.port.out.AssignmentDefinition
import io.github.silbaram.prism.api.traffic.application.port.out.RecordImpressionPort
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ConversionLogEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ImpressionLogEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ConversionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.EventReceiptRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

@Component
@Transactional
class LogPersistenceAdapter(
    private val impressions: ImpressionLogRepository,
    private val conversions: ConversionLogRepository,
    private val receipts: EventReceiptRepository,
    private val analysis: io.github.silbaram.prism.infrastructure.analysis.AnalysisRecorder
) : LoadImpressionPort, RecordImpressionPort, RecordConversionPort {
    @Transactional(readOnly = true)
    override fun loadLatestImpression(userId: String, experimentKey: String): Impression? =
        impressions.findFirstByUserIdAndExperimentKeyOrderByIdDesc(userId, experimentKey)
            ?.toImpression()

    @Transactional(readOnly = true)
    override fun loadLatestOccurredImpression(userId: String, experimentKey: String): Impression? =
        impressions.findFirstByUserIdAndExperimentKeyOrderByTimestampDescEventIdDescIdDesc(userId, experimentKey)
            ?.toImpression()

    @Transactional(readOnly = true)
    override fun loadImpression(id: Long, userId: String, experimentKey: String): Impression? =
        impressions.findById(id).orElse(null)?.takeIf { it.userId == userId && it.experimentKey == experimentKey }?.toImpression()

    private fun ImpressionLogEntity.toImpression() = Impression(requireNotNull(id), variant, eventId,
        eventId?.let { receipts.findById(it).orElse(null)?.configVersion }, timestamp.toInstant(java.time.ZoneOffset.UTC))

    // Synchronous persistence: an assignment response is sent only after its exposure commits.
    override fun recordImpression(definition: AssignmentDefinition, variantName: String, userId: String): Long {
        val recorded = impressions.save(ImpressionLogEntity(experimentKey = definition.experiment.key,
            variant = variantName, userId = userId, timestamp = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)))
        definition.window?.let { analysis.remoteExposure(recorded, it) }
        return requireNotNull(recorded.id)
    }

    override fun recordConversion(experimentKey: String, userId: String, eventName: String, impression: Impression) {
        val recorded = conversions.saveAndFlush(ConversionLogEntity(experimentKey = experimentKey, variant = impression.variantName,
            userId = userId, eventName = eventName, impressionId = impression.id))
        analysis.conversion(recorded)
    }
}
