package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.MetricDirection
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PrimaryMetric
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

data class ReleaseArm(val variant: String, val users: Long, val value: Double?, val difference: Double?,
                      val lift: Double?, val blocked: List<String>)

data class ReleaseEvidence(val review: ReleaseReview, val exceptionReason: String?)

data class ReleaseGuardrail(
    val event: String, val control: String, val minimumUsers: Long, val thresholdPoints: java.math.BigDecimal,
    val observations: List<GuardrailObservation>
)

data class GuardrailObservation(val variant: String, val users: Long, val exposed: Long)

data class ReleaseReview(
    val metric: PrimaryMetric, val control: String, val planned: Boolean, val rows: List<ReleaseArm>,
    val srm: SrmStatus, val pending: Long, val issues: List<String>, val guardrails: List<ReleaseGuardrail>,
    val comparison: GroupComparison?, val manualOnly: Boolean, val revenueCurrency: String? = null,
    val direction: MetricDirection = MetricDirection.INCREASE
) {
    val displayDecimals get() = if (metric.continuous) 3 else 2
    val valueUnit get() = metric.unit(revenueCurrency)
    val differenceUnit get() = if (metric.continuous) valueUnit else "%p"
    val eligible get() = if (issues.isEmpty()) rows.filter { it.blocked.isEmpty() }.map { it.variant } else emptyList()

    val deteriorated get() = rows.filter { row ->
        row.variant != control && row.difference != null && direction.improvement(row.difference) < 0
    }.map { it.variant }

    fun adoptionSummary(variant: String): String {
        val chosen = rows.single { it.variant == variant }
        val reference = rows.single { it.variant == control }
        fun format(value: Double?) = String.format(java.util.Locale.ROOT, "%.${displayDecimals}f", requireNotNull(value))
        val warning = if (variant in deteriorated) "주 지표 악화 · " else ""
        return "$warning${metric.label} ${direction.label} 목표 · 대조군 $control ${format(reference.value)}$valueUnit " +
            "(${reference.users}명) → $variant ${format(chosen.value)}$valueUnit (${chosen.users}명) · " +
            "차이 ${format(chosen.difference)}$differenceUnit"
    }

    fun approve(variant: String, exceptionReason: String?): ReleaseEvidence {
        requireValidInput(variant in eligible) { "채택 조건을 충족하지 않습니다. 실험 상세에서 최신 판단 근거를 확인하세요." }
        val reason = exceptionReason?.trim()?.takeIf { it.isNotBlank() }
        requireValidInput(!manualOnly || reason != null) { "검정 표본이 부족합니다. 긴급 변경 시 운영 사유를 입력하세요." }
        requireValidInput(variant !in deteriorated || reason != null) {
            "대조군 대비 주 지표가 목표 방향과 반대로 변했습니다. 예외 채택 사유를 입력하세요."
        }
        requireValidInput(reason == null || reason.length <= 500) { "운영 사유는 500자 이내로 입력하세요." }
        return ReleaseEvidence(this, reason)
    }
}

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class ReleaseReviewService(
    private val analytics: AnalyticsService,
    private val plans: AnalysisPlanRepository,
    private val observations: AnalysisObservationRepository,
    private val progress: SampleProgressService,
    private val changes: ExperimentChangeRepository,
    private val rules: GuardrailRuleRepository,
    private val conversions: ConversionLogRepository
) {
    /** The same checks run again under the release transaction's experiment lock, including closed alerts. */
    fun review(experiment: ExperimentEntity): ReleaseReview =
        review(experiment, analytics.getExperimentStats(experiment.key))

    fun review(experiment: ExperimentEntity, stats: ExperimentStats): ReleaseReview {
        val id = requireNotNull(experiment.id)
        val plan = plans.findById(id).orElse(null)
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val control = plan?.controlVariant ?: variants.firstOrNull().orEmpty()
        val metric = plan?.primaryMetric ?: PrimaryMetric.CONVERSION_RATE
        val continuous = metric.continuous
        val cohorts = if (plan == null) emptyMap() else observations.sampleCohorts(id).associateBy { it.variant }
        val means = if (continuous) observations.metricOutcomes(id).associate {
            it.variant to it.displayValues(requireNotNull(plan))
        } else emptyMap()
        val pending = cohorts.values.sumOf { it.pending }
        val end = changes.firstEndAt(id)?.let { minOf(it, experiment.endsAt ?: it) }
        val issues = mutableListOf<String>()
        if (experiment.status != ExperimentStatus.ENDED || end == null) issues.add("실험 종료 시각을 확인하세요.")
        if (!changes.wasActive(id)) issues.add("한 번도 시작하지 않은 실험입니다.")
        if (stats.stats.none { it.impressions > 0 }) issues.add("기록된 노출이 없습니다.")
        if (stats.srm.status != SrmStatus.PASS) issues.add(stats.srm.message)
        if (plan != null) {
            if (pending > 0) issues.add("관측 및 수집 대기 중인 사용자가 있습니다.")
            if (cohorts.values.any { it.invalid > 0 || end != null && it.lastExposure >= end })
                issues.add("무효 관측 또는 종료 이후 노출이 있습니다.")
            if (stats.stats.any { (cohorts[it.variant]?.enrolled ?: 0L) != it.impressions } || cohorts.keys.any { it !in variants })
                issues.add("변형별 분석 등록 인원과 노출 인원이 다릅니다.")
        }
        val rates = variants.map { name ->
            val raw = stats.stats.single { it.variant == name }
            val cohort = cohorts[name]
            val users = if (plan == null) raw.impressions else cohort?.completed ?: 0L
            val converted = if (plan == null) raw.conversions else cohort?.conversions ?: 0L
            VariantStats(name, users, converted, if (users > 0) converted * 100.0 / users else null, null)
        }
        if (rates.any { it.impressions == 0L }) issues.add("모든 참여 변형에 관측을 마친 사용자가 필요합니다.")
        val comparison = when {
            continuous -> null
            plan == null -> stats.comparison
            plan.sampleDesignJson != null -> requireNotNull(progress.get(id)).comparison
            else -> compareConversionRates(rates, stats.srm, ended = true)
        }
        val insufficient = comparison?.status == ComparisonStatus.INSUFFICIENT_DATA
        val manualOnly = plan == null && insufficient && issues.isEmpty()
        if (comparison != null && comparison.status != ComparisonStatus.AVAILABLE && !manualOnly && issues.isEmpty())
            issues.add(comparison.message)

        val monitored = rules.findByExperimentIdOrderByEventName(id).filter { it.enabled }
        val events = monitored.map { it.eventName }
        val guards = GuardrailCounts(if (events.isEmpty()) emptyList() else conversions.guardrailUsers(experiment.key, events))
        val baseline = if (continuous) means[control]?.mean else rates.find { it.variant == control }?.cvr
        if (baseline == null) issues.add("비교 기준의 측정값이 없습니다.")
        val rows = rates.map { rate ->
            val name = rate.variant
            val value = if (continuous) means[name]?.mean else rate.cvr
            val difference = if (baseline != null && value != null) value - baseline else null
            val lift = if (baseline != null && baseline > 0 && difference != null) difference * 100 / baseline else null
            val blocked = buildList {
                if (continuous && name != control) {
                    val reference = means[control]
                    val arm = means[name]
                    if (reference == null || arm == null || countDifferenceInterval(reference, arm, variants.size - 1) == null)
                        add("${metric.label} 차이의 신뢰구간을 계산할 수 없습니다.")
                }
                for (rule in monitored) {
                    if (rule.controlVariant == name) continue
                    if (guards.exposed(name) < rule.minimumUsers || guards.exposed(rule.controlVariant) < rule.minimumUsers)
                        add("${rule.eventName} 최소 표본 미달")
                    else if (rule.breached(guards, name)) add("${rule.eventName} 악화 기준 도달")
                }
            }
            ReleaseArm(name, rate.impressions, value, difference, lift, blocked)
        }
        val guardrails = monitored.map { rule ->
            ReleaseGuardrail(rule.eventName, rule.controlVariant, rule.minimumUsers, rule.thresholdPoints, variants.map { name ->
                GuardrailObservation(name, guards.users(rule.eventName, name), guards.exposed(name))
            })
        }
        return ReleaseReview(metric, control, plan != null, rows, stats.srm.status, pending, issues, guardrails, comparison, manualOnly,
            plan?.revenueCurrency, plan?.direction ?: MetricDirection.INCREASE)
    }
}
