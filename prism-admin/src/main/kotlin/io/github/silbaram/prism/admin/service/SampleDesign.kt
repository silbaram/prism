package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.requireValidInput as require
import org.apache.commons.math3.distribution.NormalDistribution
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.sqrt

data class SampleDesignInput(
    val hypothesis: String,
    val baselinePercent: Double?,
    val effectPoints: Double?,
    val powerPercent: Int,
    val dailyUsers: Long?,
    val minimumDays: Int
)

data class SampleDesign(
    val hypothesis: String,
    val baselinePercent: Double,
    val effectPoints: Double,
    val powerPercent: Int,
    val dailyUsers: Long,
    val minimumDays: Int,
    val targets: Map<String, Long>,
    val recruitmentDays: Long,
    val estimatedResultHours: Long
)

private val normal = NormalDistribution()
private val criticalValue = normal.inverseCumulativeProbability(0.975)

internal fun calculateSampleDesign(
    input: SampleDesignInput, weights: List<Pair<String, Int>>, control: String, outcomeHours: Int, latenessHours: Int
): SampleDesign {
    require(weights.size == 2 && weights.all { it.second > 0 } && weights.sumOf { it.second } == 100 &&
        weights.any { it.first == control }) { "표본 설계에는 양수 비중의 변형 2개와 유효한 대조군이 필요합니다." }
    require(outcomeHours in 1..720 && latenessHours in 0..168) {
        "관측 기간은 1–720시간, 지연 허용은 0–168시간입니다."
    }
    val hypothesis = input.hypothesis.trim()
    require(hypothesis.length in 1..1000) { "가설은 1–1,000자로 입력하세요." }
    val baseline = input.baselinePercent ?: Double.NaN
    val effect = input.effectPoints ?: Double.NaN
    require(baseline > 0 && baseline < 100 && effect.isFinite() && effect != 0.0 &&
        baseline + effect > 0 && baseline + effect < 100) {
        "기준 전환율과 MDE 적용 후 전환율은 0% 초과 100% 미만이어야 하며, MDE는 0일 수 없습니다."
    }
    require(input.powerPercent in setOf(80, 90)) { "검정력은 80% 또는 90%를 선택하세요." }
    val daily = input.dailyUsers ?: 0
    require(daily > 0 && input.minimumDays in 1..365) {
        "일일 신규 노출은 1명 이상, 최소 운영 기간은 1–365일로 입력하세요."
    }

    val controlShare = weights.first { it.first == control }.second / 100.0
    val treatmentShare = 1 - controlShare
    val pControl = baseline / 100
    val delta = effect / 100
    val pTreatment = (baseline + effect) / 100
    val pooled = controlShare * pControl + treatmentShare * pTreatment
    fun variance(p: Double) = p * (1 - p)
    // Normal approximation to the two-sided pooled two-proportion test.
    val nullVariance = variance(pooled) * (1 / controlShare + 1 / treatmentShare)
    val alternativeVariance = variance(pControl) / controlShare + variance(pTreatment) / treatmentShare
    val powerQuantile = normal.inverseCumulativeProbability(input.powerPercent / 100.0)
    val powerTotal = ((criticalValue * sqrt(nullVariance) + powerQuantile * sqrt(alternativeVariance)) / abs(delta)).pow(2)
    // Raise the total, preserving the allocation ratio, if a cohort would have fewer
    // than five expected conversions or non-conversions at the specified alternative.
    val total = maxOf(powerTotal, 5 / (controlShare * minOf(pControl, 1 - pControl)),
        5 / (treatmentShare * minOf(pTreatment, 1 - pTreatment)))
    require(total.isFinite() && total <= 1_000_000_000) { "필요 표본이 계산 범위를 초과합니다. 기준 전환율과 MDE를 확인하세요." }
    val targets = weights.associate { (name, weight) -> name to ceil(total * weight / 100).toLong() }
    val recruitmentDays = weights.maxOf { (name, weight) ->
        ceil(targets.getValue(name) / (daily * (weight / 100.0))).toLong()
    }
    val operatingDays = maxOf(recruitmentDays, input.minimumDays.toLong())
    return SampleDesign(hypothesis, baseline, effect, input.powerPercent, daily, input.minimumDays, targets,
        recruitmentDays, operatingDays * 24 + outcomeHours + latenessHours)
}
