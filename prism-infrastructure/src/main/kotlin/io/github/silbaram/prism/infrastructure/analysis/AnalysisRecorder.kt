package io.github.silbaram.prism.infrastructure.analysis

import com.fasterxml.jackson.module.kotlin.*
import io.github.silbaram.prism.core.model.AnalysisWindow
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.time.LocalDateTime

private fun identity(experimentId: Long, userId: String) = MessageDigest.getInstance("SHA-256")
    .digest("$experimentId:$userId".toByteArray()).let(java.util.HexFormat.of()::formatHex)

fun AnalysisWindow.newObservation(
    exposureId: Long, user: String, variant: String, time: LocalDateTime,
    id: String = identity(experimentId, user)
): AnalysisObservationEntity {
    val end = outcomeEnd(time)
    return AnalysisObservationEntity(id, experimentId, user, variant,
        exposureId, time, end, maturity(end), invalidReason = if (time < createdAt) "EXPOSURE_BEFORE_PLAN" else null)
}

/** Runs in the event transaction: metadata and exposure must commit or roll back together. */
@Service @Transactional(propagation = Propagation.MANDATORY)
class AnalysisRecorder(private val plans: AnalysisPlanRepository, private val observations: AnalysisObservationRepository,
                       private val experiments: ExperimentRepository, private val entityManager: EntityManager) {
    private val mapper = jacksonObjectMapper()
    fun exposure(exposure: ImpressionLogEntity, segments: Map<String, String> = emptyMap(), baseline: Double? = null,
                 baselineMeasuredAt: LocalDateTime? = null,
                 knownExperiment: ExperimentEntity? = null) {
        val experiment = knownExperiment ?: experiments.findByKey(exposure.experimentKey) ?: return
        require(experiment.key == exposure.experimentKey)
        val plan = plans.findById(experiment.id!!).orElse(null) ?: return
        // JDBC/database precision can differ from the nanosecond input still held by JPA.
        // Compare exactly the timestamp used by persisted outcome queries (DIRECT and REMOTE).
        entityManager.refresh(exposure)
        val window = AnalysisWindow(plan.experimentId, plan.outcomeHours, plan.latenessHours, plan.createdAt)
        enroll(exposure, window) { row ->
            if (segments.isNotEmpty()) {
                val allowed = mapper.readValue<Map<String, List<String>>>(plan.segmentsJson)
                row.segmentsJson = mapper.writeValueAsString(segments.filter { (key, value) -> value in allowed[key].orEmpty() })
            }
            row.baselineValue = baseline?.takeIf { baselineMeasuredAt != null && plan.baselineCutoff != null &&
                baselineMeasuredAt <= plan.baselineCutoff && baselineMeasuredAt < exposure.timestamp }
        }
    }

    // HTTP assignments have no segment or baseline metadata. Their timestamp is already at DB precision.
    fun remoteExposure(exposure: ImpressionLogEntity, window: AnalysisWindow) = enroll(exposure, window) {}

    private inline fun enroll(exposure: ImpressionLogEntity, window: AnalysisWindow, metadata: (AnalysisObservationEntity) -> Unit) {
        val id = identity(window.experimentId, exposure.userId)
        val existing = observations.lock(id)
        if (existing != null && existing.variant != exposure.variant) { existing.invalidReason = "MULTIPLE_VARIANTS"; return }
        if (existing != null && exposure.timestamp >= existing.exposedAt) return
        if (existing?.finalizedAt != null) { existing.invalidReason = "LATE_EARLIER_EXPOSURE"; return }
        val first = window.newObservation(requireNotNull(exposure.id), exposure.userId, exposure.variant, exposure.timestamp, id)
        metadata(first)
        if (existing == null) {
            entityManager.persist(first)
        } else {
            existing.exposureId = first.exposureId
            existing.exposedAt = first.exposedAt
            existing.outcomeEndsAt = first.outcomeEndsAt
            existing.maturesAt = first.maturesAt
            existing.segmentsJson = first.segmentsJson
            existing.baselineValue = first.baselineValue
            first.invalidReason?.let { existing.invalidReason = it }
        }
    }

    fun conversion(conversion: ConversionLogEntity, refundTime: LocalDateTime? = null) {
        val plan = plans.forGoal(conversion.experimentKey, conversion.eventName) ?: return
        val observation = observations.lock(identity(plan.experimentId, conversion.userId)) ?: return
        if (observation.finalizedAt != null && conversion.variant == observation.variant) {
            entityManager.refresh(conversion)
            val metric = plan.primaryMetric
            if (conversion.timestamp < metric.windowStart(observation.exposedAt) ||
                conversion.timestamp >= observation.outcomeEndsAt) return
            if (refundTime != null) {
                if (metric == PrimaryMetric.NET_REVENUE_PER_USER && refundTime < observation.maturesAt)
                    observation.invalidReason = "LATE_REFUND_AFTER_FINALIZATION"
            } else if (observation.outcomeValue == 0L || metric.continuous) {
                observation.invalidReason = "LATE_CONVERSION_AFTER_FINALIZATION"
            }
        }
    }
}
