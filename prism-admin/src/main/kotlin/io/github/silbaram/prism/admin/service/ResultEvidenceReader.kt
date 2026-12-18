package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.time.ZoneOffset

// Local snapshot. Only the explicit numeric and enum projection in ExplanationInput crosses the API boundary.
data class ResultEvidence(
    val stats: ExperimentStats, val progress: SampleProgress?, val hasGuardrails: Boolean,
    val quality: QualityReport, val plan: AnalysisPlanEntity? = null, val metric: AdvancedReport? = null,
    val pending: Long = 0, val invalid: Long = 0, val ledgerPending: Long = 0,
    val enrollmentMismatch: Boolean = false, val exposureAfterEnd: Boolean = false,
    val guardrailAlert: Boolean = false, val ended: Boolean = false,
    val guardrailFindings: List<GuardrailFinding> = emptyList(), val control: String? = plan?.controlVariant
)

// Separate the all-time charts from the test defined by the observation window.
data class ExperimentResults(
    val raw: ExperimentStats, val basis: ComparisonBasis, val plan: AnalysisPlanEntity?,
    val primary: ExperimentStats = raw, val progress: SampleProgress? = null,
    val pending: Long = 0, val invalid: Long = 0,
    val enrollmentMismatch: Boolean = false, val exposureAfterEnd: Boolean = false
)

@Service
class ResultEvidenceReader(
    private val experiments: ExperimentService, private val analytics: AnalyticsService,
    private val plans: AnalysisPlanRepository, private val observations: AnalysisObservationRepository,
    private val samples: SampleProgressService, private val advanced: AdvancedAnalysisService,
    private val changes: ExperimentChangeRepository, private val ledger: LedgerEntryRepository,
    private val guardrails: GuardrailAssessmentService,
    private val overview: ExperimentOverviewService, private val monitor: PipelineMonitor,
    private val quality: DataQualityService, manager: PlatformTransactionManager
) {
    private val snapshot = TransactionTemplate(manager).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    fun read(id: Long): ResultEvidence {
        // Both network calls (monitor here and AI in the caller) run outside the database transaction.
        val pipeline = monitor.observe()
        return requireNotNull(snapshot.execute {
            val now = LocalDateTime.now(ZoneOffset.UTC)
            val exp = experiments.getExperimentWithVariants(id)
            val results = statistics(exp, now)
            val raw = results.raw
            requireValidInput(exp.status !in setOf(ExperimentStatus.DRAFT, ExperimentStatus.SCHEDULED) ||
                raw.stats.any { it.impressions > 0 }) { "실험을 시작한 뒤 해설을 요청하세요." }
            val hasGuardrails = exp.guardrailEventNames.isNotEmpty()
            val base = ResultEvidence(results.primary, results.progress, hasGuardrails,
                quality.inspect(exp, now, pipeline), results.plan, control = results.basis.control,
                pending = results.pending, invalid = results.invalid, enrollmentMismatch = results.enrollmentMismatch,
                exposureAfterEnd = results.exposureAfterEnd, ended = exp.status == ExperimentStatus.ENDED,
                ledgerPending = ledger.countPending(id), guardrailAlert = hasGuardrails && overview.hasOpenAlert(id),
                guardrailFindings = if (hasGuardrails) guardrails.assess(exp).findings else emptyList())
            if (results.basis.primaryMetric == PrimaryMetric.CONVERSION_RATE) return@execute base
            val (report, revision) = advanced.metricEvidence(id)
            base.copy(metric = report, pending = report.pendingUsers, invalid = report.invalidUsers,
                enrollmentMismatch = raw.stats.any { (revision.enrolled[it.variant] ?: 0L) != it.impressions })
        })
    }

    fun detail(exp: ExperimentEntity): ExperimentResults = requireNotNull(snapshot.execute {
        statistics(exp, LocalDateTime.now(ZoneOffset.UTC))
    })

    private fun statistics(exp: ExperimentEntity, now: LocalDateTime): ExperimentResults {
        val id = requireNotNull(exp.id)
        val raw = analytics.getExperimentStats(exp.key)
        val plan = plans.findById(id).orElse(null)
        val results = ExperimentResults(raw, exp.comparisonBasis(plan), plan)
        if (plan == null) {
            val active = exp.variants.filter { it.weight > 0 }.map { it.name }.toSet()
            return results.copy(primary = raw.copy(stats = raw.stats.filter { it.variant in active }))
        }
        if (plan.primaryMetric != PrimaryMetric.CONVERSION_RATE) return results

        val cohorts = observations.sampleCohorts(id).associateBy { it.variant }
        val progress = plan.sampleDesignJson?.let { samples.fromCohorts(exp, it, cohorts, now) }
        val arms = exp.variants.filter { it.weight > 0 }.map { variant ->
            val cohort = cohorts[variant.name]
            val users = cohort?.completed ?: 0L
            val converted = cohort?.conversions ?: 0L
            VariantStats(variant.name, users, converted,
                if (users > 0) 100.0 * converted / users else null,
                if (users > 0) wilsonInterval(converted, users) else null)
        }
        val ended = exp.status == ExperimentStatus.ENDED
        val end = if (ended) changes.firstEndAt(id)?.let { minOf(it, exp.endsAt ?: it) } else null
        val late = ended && (end == null || cohorts.values.any { it.lastExposure >= end })
        val mismatch = raw.stats.any { (cohorts[it.variant]?.enrolled ?: 0L) != it.impressions } ||
            cohorts.keys.any { name -> arms.none { it.variant == name } }
        val pending = cohorts.values.sumOf { it.pending }
        val invalid = cohorts.values.sumOf { it.invalid }
        val comparison = when {
            mismatch -> GroupComparison(ComparisonStatus.BLOCKED, "변형별 노출과 분석 등록 인원이 다릅니다.")
            late || invalid > 0 -> GroupComparison(ComparisonStatus.BLOCKED, "무효 관측 또는 종료 이후 노출이 있어 검정을 보류합니다.")
            progress != null -> progress.comparison
            ended && pending > 0 -> GroupComparison(ComparisonStatus.INSUFFICIENT_DATA, "관측 또는 수집이 끝나지 않은 사용자가 ${pending}명입니다.")
            else -> compareConversionRates(arms, raw.srm, ended)
        }
        return results.copy(primary = raw.copy(stats = arms, comparison = comparison),
            progress = progress?.copy(comparison = comparison), pending = pending, invalid = invalid,
            enrollmentMismatch = mismatch, exposureAfterEnd = late)
    }
}
