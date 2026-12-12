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
    exposureId: Long, user: String, variant: String, time: LocalDateTime
): AnalysisObservationEntity {
    val end = outcomeEnd(time)
    return AnalysisObservationEntity(identity(experimentId, user), experimentId, user, variant,
        exposureId, time, end, maturity(end), invalidReason = if (time < createdAt) "EXPOSURE_BEFORE_PLAN" else null)
}

/** One policy per plan and batch. Both writers filter against the stored exposure time. */
class AnalysisMetadataPolicy(segmentsJson: String, private val baselineCutoff: LocalDateTime?) {
    private companion object {
        val mapper = jacksonObjectMapper()
    }

    private val allowed by lazy(LazyThreadSafetyMode.NONE) {
        mapper.readValue<Map<String, List<String>>>(segmentsJson)
    }

    fun applyTo(row: AnalysisObservationEntity, segments: Map<String, String>, baseline: Double?, measuredAt: LocalDateTime?) {
        if (segments.isNotEmpty()) {
            row.segmentsJson = mapper.writeValueAsString(segments.filter { (key, value) -> value in allowed[key].orEmpty() })
        }
        row.baselineValue = baseline?.takeIf { measuredAt != null && baselineCutoff != null &&
            measuredAt <= baselineCutoff && measuredAt < row.exposedAt }
    }
}

/** Runs in the event transaction: metadata and exposure must commit or roll back together. */
@Service @Transactional(propagation = Propagation.MANDATORY)
class AnalysisRecorder(private val plans: AnalysisPlanRepository, private val observations: AnalysisObservationRepository,
                       private val experiments: ExperimentRepository, private val entityManager: EntityManager,
                       private val writer: ObservationWriter) {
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
            AnalysisMetadataPolicy(plan.segmentsJson, plan.baselineCutoff)
                .applyTo(row, segments, baseline, baselineMeasuredAt)
        }
    }

    // HTTP assignments have no segment or baseline metadata. Their timestamp is already at DB precision.
    fun remoteExposure(exposure: ImpressionLogEntity, window: AnalysisWindow) = enroll(exposure, window) {}

    private inline fun enroll(exposure: ImpressionLogEntity, window: AnalysisWindow, metadata: (AnalysisObservationEntity) -> Unit) {
        val first = window.newObservation(requireNotNull(exposure.id), exposure.userId, exposure.variant, exposure.timestamp)
        metadata(first)
        val existing = writer.insertOrLock(first)
        if (existing.exposureId == first.exposureId) return
        if (existing.variant != first.variant) { existing.invalidReason = "MULTIPLE_VARIANTS"; return }
        if (first.exposedAt >= existing.exposedAt) return
        if (existing.finalizedAt != null) { existing.invalidReason = "LATE_EARLIER_EXPOSURE"; return }
        existing.exposureId = first.exposureId
        existing.exposedAt = first.exposedAt
        existing.outcomeEndsAt = first.outcomeEndsAt
        existing.maturesAt = first.maturesAt
        existing.segmentsJson = first.segmentsJson
        existing.baselineValue = first.baselineValue
        first.invalidReason?.let { existing.invalidReason = it }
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
