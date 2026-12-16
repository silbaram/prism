package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaAssignmentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaExposureRepository
import org.springframework.stereotype.Service
import java.time.LocalDateTime

@Service
class QaCoverageService(
    private val qaAssignments: QaAssignmentRepository,
    private val qaExposures: QaExposureRepository
) {
    fun inspect(id: Long, variants: List<String>, goal: String, now: LocalDateTime): PreflightQaCoverage {
        if (variants.isEmpty()) return PreflightQaCoverage(emptyList())
        val since = now.minusDays(ExperimentPreflightService.LOOKBACK_DAYS)
        val assignments = qaAssignments.countActiveByVariant(id, now, variants).associate { it.variant to it.total }
        val evidence = if (assignments.isEmpty()) emptyMap() else {
            qaExposures.findCurrentEvidence(id, goal, since, now).associateBy { it.variant }
        }
        val rows = variants.map { name ->
            val count = assignments[name] ?: 0L
            val observation = evidence[name]
            val stage = when {
                count == 0L -> PreflightQaStage.ASSIGNMENT_NEEDED
                observation?.lastExposureAt == null -> PreflightQaStage.EXPOSURE_PENDING
                observation.lastConversionAt == null -> PreflightQaStage.CONVERSION_PENDING
                observation.lastConversionFromRecentExposureAt == null -> PreflightQaStage.RECENT_EXPOSURE_CONVERSION_PENDING
                else -> PreflightQaStage.COMPLETE
            }
            PreflightQaVariant(name, count, observation?.lastExposureAt, observation?.lastConversionAt, stage)
        }
        return PreflightQaCoverage(rows)
    }
}
