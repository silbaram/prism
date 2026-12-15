package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentChangeRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.Locale
import kotlin.math.abs

data class ExitSignal(val path: String, val reference: TransitionRate, val candidate: TransitionRate, val delta: Double)
data class FollowUpBasis(
    val review: ReleaseReview, val candidate: ReleaseArm?, val exit: ExitSignal?,
    val changedFields: List<String> = emptyList()
)
data class FollowUp(val observations: List<String>, val hypothesis: String? = null, val assisted: Boolean = false)

@Service
class FollowUpEvidenceReader(
    private val experiments: ExperimentService, private val reviews: ReleaseReviewService,
    private val changes: ExperimentChangeRepository, private val journeys: SessionJourneyService
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun read(id: Long): FollowUpBasis {
        val exp = experiments.getExperimentById(id)
        requireValidInput(exp.status == ExperimentStatus.ENDED) { "실험을 종료한 뒤 가설을 검토하세요." }
        val review = reviews.review(exp)
        val candidate = review.rows.filter { it.variant != review.control && it.difference != null }
            .maxByOrNull { abs(requireNotNull(it.difference)) }
        if (candidate == null || review.issues.isNotEmpty() || review.manualOnly || review.rows.any { it.blocked.isNotEmpty() })
            return FollowUpBasis(review, candidate, null)

        val end = requireNotNull(changes.firstEndAt(id)).let { minOf(it, exp.endsAt ?: it) }
        val report = journeys.report(exp.key, SessionJourneyQuery(end.minusDays(30), end))
        fun settings(name: String) = exp.variants.single { it.name == name }.settingsJson
        return FollowUpBasis(review, candidate, exitSignal(report.comparisons, review.control, candidate.variant),
            changedSettings(settings(review.control), settings(candidate.variant)))
    }
}

internal fun changedSettings(control: String?, candidate: String?): List<String> {
    if (control == null || candidate == null) return emptyList()
    val baseline = FeatureSettings.readValues(control)
    val treatment = FeatureSettings.readValues(candidate)
    return baseline.keys.filter { it in treatment && baseline[it] != treatment[it] }.sorted()
}

// Only compare unambiguous page-to-exit transitions at the same step in both variants.
internal fun exitSignal(edges: List<FlowComparison>, control: String, candidate: String): ExitSignal? =
    edges.mapNotNull { comparison ->
        val edge = comparison.edge
        if (edge.from.kind != SessionFlowKind.PAGE || edge.from.labels.size != 1 ||
            edge.to.kind != SessionFlowKind.ENDED || edge.to.labels != edge.from.labels) return@mapNotNull null
        val baseline = comparison.rates.find { it.variant == control && it.reached >= 10 } ?: return@mapNotNull null
        val treatment = comparison.rates.find { it.variant == candidate && it.reached >= 10 } ?: return@mapNotNull null
        val delta = requireNotNull(treatment.percent) - requireNotNull(baseline.percent)
        if (delta > 0) ExitSignal(edge.from.labels.single(), baseline, treatment, delta) else null
    }.maxByOrNull { it.delta }

@Service
class FollowUpService(private val reader: FollowUpEvidenceReader, private val ai: ExperimentAiClient) {
    // Release the read transaction before contacting a provider.
    fun suggest(id: Long): FollowUp = proposeFollowUp(reader.read(id)) { payload ->
        ai.complete(
            "Select a follow-up A/B test strategy from aggregate observations. Return a JSON object with only the key strategy containing one of the allowed codes. " +
                "REPLICATE repeats the design with fresh traffic. CLARIFY tests clearer wording. " +
                "SIMPLIFY removes one unnecessary step. ISOLATE tests one of multiple changed settings at a time. " +
                "Do not infer significance, winners or causation.", payload, 64)
    }
}

private enum class Strategy { REPLICATE, CLARIFY, SIMPLIFY, ISOLATE }
private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

private fun strategy(response: String?, allowed: List<Strategy>): Strategy? {
    if (response == null) return null
    val json = try { mapper.readTree(response) } catch (_: JsonProcessingException) { return null }
    if (!json.isObject || json.size() != 1) return null
    return allowed.find { it.name == json.path("strategy").textValue() }
}

internal fun proposeFollowUp(basis: FollowUpBasis, choose: (String) -> String?): FollowUp {
    val (review, candidate, exit, fields) = basis
    val blocks = buildList {
        addAll(review.issues)
        if (review.manualOnly) add("검정 표본이 부족합니다. 표본 설계를 확인하세요.")
        for (row in review.rows) addAll(row.blocked.map { "${row.variant} · $it" })
        if (candidate?.difference == null) add("비교할 변형별 측정값이 필요합니다.")
    }
    if (blocks.isNotEmpty()) return FollowUp(blocks.distinct())
    val arm = requireNotNull(candidate)
    val reference = review.rows.single { it.variant == review.control }
    val difference = requireNotNull(arm.difference)
    val metric = review.metric.label
    val unit = review.differenceUnit
    val observations = buildList {
        add("$metric ${review.direction.label} 목표 · 대조군 ${reference.variant} ${reference.users}명 · 비교군 ${arm.variant} ${arm.users}명 · " +
            "$metric 차이(비교군 − 대조군) ${String.format(Locale.ROOT, "%+.${review.displayDecimals}f", difference)}$unit")
        if (fields.isNotEmpty()) add("두 변형에서 값이 다른 설정 · " + fields.joinToString())
        if (fields.size > 1) add("여러 설정을 함께 바꿨으므로 개별 설정의 효과를 구분할 수 없습니다.")
        if (review.rows.size > 2) add("대조군과의 절대 차이가 가장 큰 변형을 탐색 대상으로 골랐습니다.")
        if (!review.planned) add("사전 계획 없이 집계한 값입니다. 늦게 도착하는 전환에 따라 달라질 수 있습니다.")
        if (exit != null) add("종료 전 30일 주요 경로에서 ${exit.path} 도달 후 종료 추정 비율이 " +
            "${reference.variant} ${exit.reference.moved}/${exit.reference.reached}세션, " +
            "${arm.variant} ${exit.candidate.moved}/${exit.candidate.reached}세션입니다. 이탈 원인은 별도 확인하세요.")
    }
    // Never serialize the review, variant labels, session paths, free text or raw model output.
    val allowed = buildList {
        if (fields.size > 1) add(Strategy.ISOLATE)
        add(if (exit != null) Strategy.SIMPLIFY else Strategy.REPLICATE)
        add(Strategy.CLARIFY)
    }
    val payload = mapper.writeValueAsString(mapOf(
        "metric" to review.metric.name, "direction" to review.direction.name, "planned" to review.planned, "groups" to review.rows.size,
        "controlUsers" to reference.users, "comparisonUsers" to arm.users, "difference" to difference,
        "exitDifferencePoints" to exit?.delta, "changedFieldCount" to fields.size, "allowed" to allowed
    ))
    val selected = strategy(choose(payload), allowed)
    val strategy = selected ?: allowed.first()
    val hypothesis = when (strategy) {
        Strategy.ISOLATE -> "나머지 설정을 대조군과 같게 유지하고 ${fields.first()} 값만 비교군과 같게 바꾸면 $metric 지표가 대조군과 달라질 것이다."
        Strategy.REPLICATE -> when {
            difference == 0.0 -> "신규 사용자로 실험을 반복해도 두 변형의 $metric 차이는 사전에 정한 실무 허용 범위 이내일 것이다."
            difference > 0 -> "신규 사용자로 같은 실험을 반복하면 비교군의 $metric 지표가 대조군보다 높을 것이다."
            else -> "신규 사용자로 같은 실험을 반복하면 비교군의 $metric 지표가 대조군보다 낮을 것이다."
        }
        Strategy.CLARIFY -> "목표 행동 직전의 안내 문구를 한 문장으로 명확히 바꾸면 기존 문구보다 $metric 지표가 ${review.direction.label}할 것이다."
        Strategy.SIMPLIFY -> "종료 비율이 높았던 단계에서 선택 입력 한 개를 제거하면 기존 흐름보다 $metric 지표가 ${review.direction.label}할 것이다."
    }
    val notes = if (strategy == Strategy.ISOLATE)
        observations + "설정 이름 순으로 첫 항목을 예시에 넣었습니다. 검증할 항목을 선택하고 나머지는 대조군 값으로 맞추세요."
    else observations
    return FollowUp(notes, hypothesis, selected != null)
}
