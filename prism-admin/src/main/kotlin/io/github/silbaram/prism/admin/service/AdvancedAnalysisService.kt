package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.MetricOutcomeGroup
import org.springframework.stereotype.Service

data class AdvancedGroup(val variant: String, val users: Long, val conversions: Long, val rate: Double?, val baselineUsers: Long)
data class AdvancedComparison(val variant: String, val difference: Double?, val sequential: AnalysisInterval?,
    val bayesian: BayesianEffect?, val cuped: CupedEffect?)
data class SegmentEffect(val key: String, val value: String?, val group: AdvancedGroup, val difference: Double?)
data class MetricResult(val variant: String, val users: Long, val mean: Double?, val difference: Double?,
                       val interval: AnalysisInterval?, val numerator: java.math.BigDecimal? = null,
                       val denominator: java.math.BigDecimal? = null)
data class AdvancedReport(val plan: AnalysisPlanEntity?, val queue: PendingObservations = PendingObservations(), val invalidUsers: Long = 0,
    val srm: SrmResult? = null, val message: String = "시작 전 분석 계획을 설정하세요.", val available: Boolean = false,
    val groups: List<AdvancedGroup> = emptyList(), val comparisons: List<AdvancedComparison> = emptyList(),
    val segments: List<SegmentEffect> = emptyList(), val metricResults: List<MetricResult> = emptyList()) {
    val pendingUsers get() = queue.total
}

@Service
class AdvancedAnalysisService(private val reader: AnalysisSnapshotReader) {
    private data class Cached(val revision: AnalysisRevision, val report: AdvancedReport)
    private val cache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
        .maximumSize(64).expireAfterAccess(java.time.Duration.ofMinutes(10)).build<Long, Cached>()
    private val locks = Array(64) { Any() }

    fun report(id: Long): AdvancedReport = synchronized(locks[Math.floorMod(id.hashCode(), locks.size)]) {
        // Wait for concurrent report generation before borrowing a database connection.
        val revision = reader.revision(id)
        cache.getIfPresent(id)?.takeIf { it.revision == revision }?.let { return@synchronized it.report }
        val snapshot = reader.load(id)
        val report = calculate(snapshot)
        cache.put(id, Cached(snapshot.state.revision, report))
        report
    }

    // The explanation reader already holds a repeatable-read snapshot. Do not wait for the
    // report cache lock while holding a connection, or load user-level conversion samples.
    internal fun metricEvidence(id: Long): Pair<AdvancedReport, AnalysisRevision> {
        val snapshot = reader.load(id)
        return calculate(snapshot) to snapshot.state.revision
    }

    private fun calculate(snapshot: AnalysisSnapshot): AdvancedReport {
        val plan = snapshot.state.plan ?: return AdvancedReport(null)
        val revision = snapshot.state.revision
        val overall = snapshot.overall
        val segmented = snapshot.segmented
        val variants = snapshot.state.weights.filter { it.second > 0 }.map { it.first }
        val srm = sampleRatioMismatch(snapshot.state.weights, revision.enrolled, revision.uniqueUsers)
        if (plan.primaryMetric != PrimaryMetric.CONVERSION_RATE)
            return metricReport(plan, revision, srm, variants, snapshot.counts)
        val invalid = revision.invalid
        val available = srm.status == SrmStatus.PASS && invalid == 0L && plan.controlVariant in variants
        fun group(name: String, values: AnalysisMoments) = AdvancedGroup(name, values.n, values.successes, values.rate, values.baselineCount)
        val control = overall[plan.controlVariant]
        val comparisons = variants.filter { it != plan.controlVariant }.map { variant ->
            val treatment = overall.getValue(variant)
            AdvancedComparison(variant, if (control?.rate != null && treatment.rate != null) treatment.rate!! - control.rate!! else null,
                if (available && control != null) sequentialDifference(control, treatment, variants.size) else null,
                if (available && control != null) bayesianEffect(control, treatment, plan.direction) else null,
                if (available && control != null && plan.cupedEnabled) cupedEffect(control, treatment) else null)
        }
        val segments = segmented.flatMap { (segment, groups) ->
            val reference = groups[plan.controlVariant]?.rate
            groups.map { (variant, stats) -> SegmentEffect(segment.first, segment.second, group(variant, stats),
                if (reference != null && stats.rate != null) stats.rate!! - reference else null) }
        }
        return AdvancedReport(plan, revision.queue, invalid, srm,
            if (invalid > 0) "늦은 이벤트 또는 변형 중복 등 무효 데이터가 있어 추론을 차단했습니다."
            else if (srm.status != SrmStatus.PASS) srm.message
            else "고정된 관측 기간을 마친 사용자만 분석합니다. 기존 전체 기간 CVR과 분모가 다릅니다.",
            available, overall.map { group(it.key, it.value) }, comparisons, segments)
    }

    private fun metricReport(plan: AnalysisPlanEntity, revision: AnalysisRevision, srm: SrmResult,
                            variants: List<String>, groups: List<MetricOutcomeGroup>): AdvancedReport {
        val byVariant = groups.associate { it.variant to it.displayValues(plan) }
        val control = byVariant[plan.controlVariant]
        val end = revision.metricEndAt
        val blocked = when {
            revision.invalid > 0 -> "무효 관측이 있습니다. 중복 노출, 늦은 이벤트, 주문 금액·통화·상품 수를 확인하세요."
            plan.customMetric != null && groups.any { it.mean == null } -> "분모가 0인 변형은 미측정입니다. 차이의 신뢰구간을 계산할 수 없습니다."
            srm.status != SrmStatus.PASS -> srm.message
            end == null -> "실험을 종료하면 대조군 대비 차이의 신뢰구간을 확인할 수 있습니다."
            revision.pending > 0 -> "모든 사용자의 관측 기간과 수집 대기가 끝나면 신뢰구간을 계산합니다."
            groups.any { it.lastExposure >= end } -> "종료 시각 이후의 노출이 있어 신뢰구간을 계산할 수 없습니다."
            else -> null
        }
        val rows = variants.map { name ->
            val arm = byVariant[name]
            val result = if (name == plan.controlVariant || control?.mean == null || arm?.mean == null)
                MetricResult(name, arm?.users ?: 0, arm?.mean, null, null)
            else MetricResult(name, arm.users, arm.mean, arm.mean!! - control.mean!!,
                when {
                    blocked != null -> null
                    plan.primaryMetric.retentionDay != null -> retentionDifference(control, arm, variants.size)
                    else -> countDifferenceInterval(control, arm, variants.size - 1)
                })
            result.copy(numerator = arm?.numerator, denominator = arm?.denominator)
        }
        return AdvancedReport(plan, revision.queue, revision.invalid, srm,
            blocked ?: if (plan.primaryMetric.retentionDay != null) "정해진 24시간 안에 목표 행동을 한 사용자 비율입니다."
            else "관측이 완료된 사용자 기준입니다. 변형별 표본이 2명 미만이거나 양쪽 분산이 모두 0이면 구간을 표시하지 않습니다.",
            available = rows.any { it.interval != null }, metricResults = rows)
    }
}
