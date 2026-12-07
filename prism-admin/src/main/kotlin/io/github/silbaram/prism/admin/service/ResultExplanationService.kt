package io.github.silbaram.prism.admin.service

import org.springframework.stereotype.Service
import java.time.LocalDateTime
import java.time.ZoneOffset

enum class ExplanationSource { AI_ASSISTED, LOCAL, MODEL_UNAVAILABLE }

data class ResultExplanation(
    val observedAt: LocalDateTime,
    val source: ExplanationSource,
    val provider: String?,
    val usesSamplePlan: Boolean,
    val decision: String,
    val reason: String,
    val observations: List<VariantStats>,
    val checks: List<String>
)

internal enum class ExplanationCheck(val description: String) {
    GOAL_EVENT("목표 이벤트 이름과 서비스에서 전송하는 이벤트 이름이 일치하는지 확인하세요."),
    ALLOCATION("설정한 변형 가중치와 실제 변형별 노출 인원을 비교하세요."),
    EXPOSURE_INTEGRITY("중복 변형 노출, 누락된 노출, 잘못된 변형 식별자가 있는지 확인하세요."),
    SAMPLE_SIZE("변형별 관측 인원과 필요한 표본 수를 확인하세요."),
    SAMPLE_WINDOW("최소 운영 기간과 전환 관측 기간이 끝났는지 확인하세요."),
    COLLECTION("수집 상태에서 이벤트 처리 대기와 거절 현황을 확인하세요."),
    ANALYSIS_PLAN("사전에 정한 가설, 목표 지표와 분석 계획을 다시 확인하세요."),
    COMPARISON("실험 검정의 비교 방식과 신뢰구간을 함께 확인하세요."),
    GUARDRAILS("가드레일 이벤트의 변형별 집계를 확인하세요.")
}

// The model only sees these bounded facts. Experiment, event and variant names stay in Admin.
internal data class ExplanationInput(
    val srm: SrmStatus,
    val comparison: ComparisonStatus,
    val goalDefined: Boolean,
    val targetsReached: Boolean?,
    val minimumDaysReached: Boolean?,
    val pendingObservations: Long?,
    val groups: List<ExplanationGroup>,
    val allowedChecks: List<ExplanationCheck>
)

internal data class ExplanationGroup(val id: Int, val exposed: Long, val converted: Long?, val cvr: Double?)

internal data class ExplanationSelection(val groups: List<Int>, val checks: List<ExplanationCheck>)

@Service
class ResultExplanationService(private val model: ResultExplanationModel) {
    fun explain(stats: ExperimentStats, progress: SampleProgress?, hasGuardrails: Boolean): ResultExplanation {
        val observedAt = LocalDateTime.now(ZoneOffset.UTC)
        val comparison = progress?.comparison ?: stats.comparison
        val decision = when {
            stats.goalEventName == null -> "목표 이벤트 미설정" to "목표 이벤트를 지정해야 전환율을 계산할 수 있습니다."
            stats.srm.status == SrmStatus.MISMATCH || stats.srm.status == SrmStatus.INVALID_DATA ->
                "판단 보류" to stats.srm.message
            stats.srm.status == SrmStatus.INSUFFICIENT_DATA -> "표본 부족" to stats.srm.message
            comparison.status == ComparisonStatus.NOT_ENDED -> "실험 종료 대기" to comparison.message
            comparison.status == ComparisonStatus.INSUFFICIENT_DATA -> "관측 조건 미충족" to comparison.message
            comparison.status == ComparisonStatus.BLOCKED -> "판단 보류" to comparison.message
            else -> "검정 결과 확인 가능" to comparison.message
        }
        val pending = progress?.rows?.sumOf { it.pending }
        val checks = buildList {
            if (stats.goalEventName == null) add(ExplanationCheck.GOAL_EVENT)
            when (stats.srm.status) {
                SrmStatus.MISMATCH -> add(ExplanationCheck.ALLOCATION)
                SrmStatus.INVALID_DATA -> add(ExplanationCheck.EXPOSURE_INTEGRITY)
                SrmStatus.INSUFFICIENT_DATA -> add(ExplanationCheck.SAMPLE_SIZE)
                SrmStatus.PASS -> Unit
            }
            if (progress?.targetsReached == false || comparison.status == ComparisonStatus.INSUFFICIENT_DATA) {
                add(ExplanationCheck.SAMPLE_SIZE)
            }
            if (progress?.minimumDaysReached == false || (pending ?: 0) > 0 || comparison.status == ComparisonStatus.NOT_ENDED) {
                add(ExplanationCheck.SAMPLE_WINDOW)
            }
            if (comparison.status == ComparisonStatus.AVAILABLE && stats.srm.status == SrmStatus.PASS) {
                add(ExplanationCheck.COMPARISON)
            }
            if (hasGuardrails) add(ExplanationCheck.GUARDRAILS)
            add(ExplanationCheck.COLLECTION)
            add(ExplanationCheck.ANALYSIS_PLAN)
        }.distinct()
        val variants = stats.stats.filter { it.impressions > 0 }.sortedByDescending { it.impressions }.take(8)
        val input = ExplanationInput(stats.srm.status, comparison.status, stats.goalEventName != null,
            progress?.targetsReached, progress?.minimumDaysReached, pending,
            variants.mapIndexed { index, variant -> ExplanationGroup(index + 1, variant.impressions, variant.conversions, variant.cvr) }, checks)
        val selection = model.prioritize(input)
        val source = when {
            selection != null -> ExplanationSource.AI_ASSISTED
            model.configured -> ExplanationSource.MODEL_UNAVAILABLE
            else -> ExplanationSource.LOCAL
        }
        val observations = selection?.groups?.map { variants[it - 1] } ?: variants.take(2)
        // The first check follows the authoritative diagnosis and stays visible even if the model prefers other checks.
        val selectedChecks = (listOf(checks.first()) + (selection?.checks ?: checks)).distinct().take(3)
        return ResultExplanation(observedAt, source, model.providerLabel.takeIf { selection != null }, progress != null,
            decision.first, decision.second,
            observations, selectedChecks.map { it.description })
    }
}
