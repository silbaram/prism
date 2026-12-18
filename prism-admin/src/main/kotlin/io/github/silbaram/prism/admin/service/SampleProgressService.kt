package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.SampleCohort
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisObservationRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisPlanRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentChangeRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneOffset

data class SampleProgressRow(val variant: String, val completed: Long, val target: Long, val pending: Long) {
    val reached: Boolean get() = completed >= target
}

data class SampleProgress(
    val design: SampleDesign,
    val rows: List<SampleProgressRow>,
    val minimumDaysReached: Boolean,
    val firstExposure: LocalDateTime?,
    val comparison: GroupComparison
) {
    val targetsReached: Boolean get() = rows.all { it.reached }
}

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class SampleProgressService(
    private val plans: AnalysisPlanRepository,
    private val experiments: ExperimentRepository,
    private val observations: AnalysisObservationRepository,
    private val changes: ExperimentChangeRepository,
    private val impressions: ImpressionLogRepository
) {
    private val mapper = jacksonObjectMapper()

    fun get(id: Long, now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)): SampleProgress? {
        val serialized = plans.findById(id).orElse(null)?.sampleDesignJson ?: return null
        val experiment = experiments.findById(id).orElseThrow()
        val cohorts = observations.sampleCohorts(id).associateBy { it.variant }
        return fromCohorts(experiment, serialized, cohorts, now)
    }

    internal fun fromCohorts(experiment: ExperimentEntity, serialized: String, cohorts: Map<String, SampleCohort>,
                             now: LocalDateTime): SampleProgress {
        val id = requireNotNull(experiment.id)
        val design = mapper.readValue<SampleDesign>(serialized)
        val rows = design.targets.map { (variant, target) ->
            val cohort = cohorts[variant]
            SampleProgressRow(variant, cohort?.completed ?: 0, target, cohort?.pending ?: 0)
        }
        val firstExposure = cohorts.values.minOfOrNull { it.firstExposure }
        val ended = experiment.status == ExperimentStatus.ENDED
        val endAt = if (ended) changes.firstEndAt(id) else null
        val deadline = listOfNotNull(now, experiment.endsAt, endAt).min()
        val minimumDaysReached = firstExposure != null && (!ended || endAt != null) &&
            firstExposure.plusDays(design.minimumDays.toLong()) <= deadline
        val comparison = when {
            !ended -> GroupComparison(ComparisonStatus.NOT_ENDED, "실험 종료 후 고정 표본 검정을 확인할 수 있습니다.")
            !minimumDaysReached || rows.any { !it.reached } ->
                GroupComparison(ComparisonStatus.INSUFFICIENT_DATA, "최소 운영 기간과 두 변형의 목표 표본을 모두 충족해야 합니다.")
            cohorts.values.any { it.pending > 0 } ->
                GroupComparison(ComparisonStatus.INSUFFICIENT_DATA, "등록된 사용자의 전환 관측과 수집 대기가 끝나기를 기다리고 있습니다.")
            cohorts.values.any { it.invalid > 0 || it.lastExposure >= deadline } ->
                GroupComparison(ComparisonStatus.BLOCKED, "무효 관측 또는 실험 종료 이후의 노출이 있어 검정을 보류합니다.")
            else -> {
                val srm = sampleRatioMismatch(experiment.variants.map { it.name to it.weight },
                    cohorts.mapValues { it.value.enrolled }, impressions.countExposedUsers(experiment.key))
                compareConversionRates(rows.map { row ->
                    VariantStats(row.variant, row.completed, cohorts.getValue(row.variant).conversions, null, null)
                }, srm, ended = true)
            }
        }
        return SampleProgress(design, rows, minimumDaysReached, firstExposure, comparison)
    }
}
