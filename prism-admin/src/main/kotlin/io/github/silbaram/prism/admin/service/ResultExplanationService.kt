package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.annotation.JsonProperty
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDateTime

enum class ExplanationSource { AI_ASSISTED, LOCAL, MODEL_UNAVAILABLE, CONFIGURATION_ERROR }

data class ExplanationObservation(
    val variant: String, val users: Long, val value: Double?, val converted: Long? = null,
    val difference: Double? = null, val interval: AnalysisInterval? = null,
    val numerator: BigDecimal? = null, val denominator: BigDecimal? = null
)

data class ResultExplanation(
    val observedAt: LocalDateTime, val source: ExplanationSource, val provider: String?,
    val planned: Boolean, val metricLabel: String, val unit: String, val differenceUnit: String,
    val control: String?, val conversion: Boolean, val ready: Boolean,
    val decision: String, val reason: String, val warnings: List<String>,
    val srm: SrmResult, val pValue: Double?, val observations: List<ExplanationObservation>,
    val checks: List<String>, val ledgerPending: Long, val hasGuardrails: Boolean,
    val qualityWindowMinutes: Long, val monitoringConfigured: Boolean, val localSampleOnly: Boolean
)

internal enum class ExplanationCheck(val description: String) {
    ALLOCATION("설정한 변형 가중치와 실제 변형별 노출 인원을 비교하세요."),
    EXPOSURE_INTEGRITY("중복 변형 노출, 누락된 노출, 잘못된 변형 식별자가 있는지 확인하세요."),
    SAMPLE_SIZE("변형별 관측 인원과 필요한 표본 수를 확인하세요."),
    SAMPLE_WINDOW("최소 운영 기간과 전환 관측 기간이 끝났는지 확인하세요."),
    COLLECTION("데이터 품질 진단에서 노출 누락과 수집 지연을 확인하세요."),
    LEDGER("원장에 요청한 구매·환불이 반영된 뒤 해설을 갱신하세요."),
    ANALYSIS_PLAN("사전에 정한 가설, 목표 지표와 분석 계획을 다시 확인하세요."),
    COMPARISON("검정 방식과 신뢰구간을 함께 확인하세요."),
    GUARDRAILS("가드레일 이벤트의 변형별 집계를 확인하세요.")
}

// Never add user-controlled strings, entities, diagnostic messages or identifiers to these types.
internal data class ExplanationInput(
    val metric: PrimaryMetric, val direction: MetricDirection?,
    val numerator: MetricNumerator?, val denominator: MetricDenominator?,
    val srm: SrmStatus, val comparison: ComparisonStatus, @get:JsonProperty("pValue") val pValue: Double?,
    val targetsReached: Boolean?, val minimumDaysReached: Boolean?,
    val pendingObservations: Long, val invalidObservations: Long, val pendingTransactions: Long,
    val groups: List<ExplanationGroup>, val requiredChecks: List<ExplanationCheck>,
    val allowedChecks: List<ExplanationCheck>
)

internal data class ExplanationGroup(
    val id: Int, val control: Boolean, val users: Long, val converted: Long?,
    val value: Double?, val difference: Double?, val lower: Double?, val upper: Double?, val target: Long?
)

internal data class ExplanationSelection(val groups: List<Int>, val checks: List<ExplanationCheck>)

@Service
class ResultExplanationService(private val model: ResultExplanationModel) {
    fun explain(evidence: ResultEvidence): ResultExplanation = with(evidence) {
        val findings = diagnostics()
        val first = findings.firstOrNull()
        val ready = first == null
        val comparison = progress?.comparison ?: stats.comparison
        val conversion = metric == null
        val p = comparison.pValue.takeIf { ready && conversion }
        val rows = metric?.metricResults?.map {
            ExplanationObservation(it.variant, it.users, it.mean, difference = it.difference.takeIf { ready },
                interval = it.interval.takeIf { ready }, numerator = it.numerator, denominator = it.denominator)
        } ?: stats.stats.map { row ->
            ExplanationObservation(row.variant, row.impressions, row.cvr, row.conversions,
                interval = row.confidenceInterval?.let { AnalysisInterval(it.lower, it.upper) })
        }
        // Apply the privacy threshold to every arm, including those outside the bounded AI shortlist.
        val smallSample = rows.size < 2 || rows.any { it.users < model.minGroupUsers } ||
            findings.any { it.decision == ExplanationVerdict.SAMPLE }
        val monetary = plan?.primaryMetric == PrimaryMetric.NET_REVENUE_PER_USER ||
            plan?.customMetric?.numerator == MetricNumerator.NET_REVENUE
        val candidates = rows.take(8)
        val required = findings.map { it.check }.distinct()
        val checks = buildList {
            addAll(required)
            if (ready) add(ExplanationCheck.COMPARISON)
            if (hasGuardrails) add(ExplanationCheck.GUARDRAILS)
            add(ExplanationCheck.COLLECTION)
            add(ExplanationCheck.ANALYSIS_PLAN)
        }.distinct()
        val status = first?.decision?.status ?: ComparisonStatus.AVAILABLE
        val input = ExplanationInput(plan?.primaryMetric ?: PrimaryMetric.CONVERSION_RATE, plan?.direction,
            plan?.customMetric?.numerator, plan?.customMetric?.denominator, stats.srm.status, status, p,
            progress?.targetsReached, progress?.minimumDaysReached, pending, invalid, ledgerPending,
            candidates.mapIndexed { index, row ->
                val interval = row.interval.takeUnless { monetary }
                ExplanationGroup(index + 1, row.variant == control, row.users, row.converted,
                    row.value.takeUnless { monetary }, row.difference.takeUnless { monetary }, interval?.lower, interval?.upper,
                    progress?.design?.targets?.get(row.variant))
            }, required, checks)
        val selection = if (smallSample) null else model.prioritize(input)
        val localSampleOnly = smallSample && model.status.ready
        val source = if (localSampleOnly) ExplanationSource.LOCAL else model.status.source(selection != null)
        // AI can reorder evidence, never suppress a warning, a control, or another arm.
        val ordered = (selection?.groups.orEmpty().map { candidates[it - 1] } + rows).distinct()
        val next = (required + checks.first() + selection?.checks.orEmpty() + checks).distinct().take(maxOf(3, required.size))
        val interpretation = when {
            first != null -> first.reason
            !conversion -> {
                val intervals = rows.mapNotNull { it.interval }
                val uncertain = intervals.count { it.lower <= 0 && it.upper >= 0 }
                "대조군과 비교한 ${intervals.size}개 구간 중 ${uncertain}개가 0을 포함합니다. " +
                    "0을 포함하면 차이의 방향을 확정하기 어렵습니다."
            }
            p == null -> comparison.message
            p < 0.05 -> "전체 검정에서 전환율 차이가 관측됐습니다. 이 결과만으로 개별 승자를 정할 수 없습니다."
            else -> "전체 검정에서 전환율 차이를 확인할 근거가 부족합니다. 두 결과가 같다는 뜻은 아닙니다."
        }
        return ResultExplanation(quality.checkedAt, source,
            model.status.providerLabel.takeIf { selection != null }, plan != null || progress != null,
            plan?.metricLabel ?: "전환율", plan?.displayUnit ?: "%", plan?.differenceUnit ?: "%p",
            control, conversion, ready, first?.decision?.label ?: "검정 결과 확인 가능", interpretation,
            findings.drop(1).map { it.reason }, stats.srm, p, ordered, next.map { it.description },
            ledgerPending, hasGuardrails, quality.windowMinutes, quality.pipeline != PipelineObservationState.NOT_CONFIGURED, localSampleOnly)
    }
}
