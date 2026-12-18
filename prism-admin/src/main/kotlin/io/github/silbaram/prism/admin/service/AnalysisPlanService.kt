package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.security.core.context.SecurityContextHolder
import java.time.*
import io.github.silbaram.prism.admin.exception.requireValidInput as require

data class ComparisonBasis(val control: String?, val planned: Boolean, val primaryMetric: PrimaryMetric)

internal fun ExperimentEntity.comparisonBasis(plan: AnalysisPlanEntity?) = ComparisonBasis(
    plan?.controlVariant ?: variants.firstOrNull { it.weight > 0 }?.name,
    plan != null,
    plan?.primaryMetric ?: PrimaryMetric.CONVERSION_RATE
)

data class AnalysisPlanInput(val controlVariant: String, val outcomeHours: Int = 24, val latenessHours: Int = 24,
    val segments: Map<String, List<String>> = emptyMap(), val cupedEnabled: Boolean = false, val baselineCutoff: LocalDateTime? = null, val baselineMetric: String? = null,
    val sampleDesign: SampleDesignInput? = null, val primaryMetric: PrimaryMetric = PrimaryMetric.CONVERSION_RATE,
    val revenueCurrency: String? = null, val direction: MetricDirection = MetricDirection.INCREASE,
    val customMetric: CustomMetric? = null)

@Service @Transactional
class AnalysisPlanService(private val population: PopulationService, private val experiments: ExperimentRepository,
                          private val impressions: ImpressionLogRepository, private val plans: AnalysisPlanRepository,
                          private val changes: ExperimentChangeRepository) {
    private val mapper = jacksonObjectMapper()
    @Transactional(readOnly = true)
    fun controlVariant(id: Long): String? = plans.findById(id).orElse(null)?.controlVariant

    @Transactional(readOnly = true)
    fun comparisonBasis(experiment: ExperimentEntity): ComparisonBasis {
        val plan = plans.findById(requireNotNull(experiment.id)).orElse(null)
        return experiment.comparisonBasis(plan)
    }

    @Transactional(readOnly = true)
    fun previewSampleDesign(id: Long, input: SampleDesignInput, control: String, outcomeHours: Int, latenessHours: Int): SampleDesign {
        val experiment = experiments.findById(id).orElseThrow { io.github.silbaram.prism.admin.exception.ExperimentNotFoundException(id) }
        validateDraft(experiment, id)
        return calculateSampleDesign(input, experiment.variants.filter { it.weight > 0 }.map { it.name to it.weight },
            control, outcomeHours, latenessHours)
    }

    fun create(id: Long, input: AnalysisPlanInput): AnalysisPlanEntity {
        population.lock()
        val experiment = experiments.findForUpdate(id) ?: throw io.github.silbaram.prism.admin.exception.ExperimentNotFoundException(id)
        validateDraft(experiment, id)
        val metric = input.primaryMetric
        require((metric == PrimaryMetric.CUSTOM) == (input.customMetric != null) && input.customMetric?.valid() != false) {
            "사용자 정의 지표의 이름, 분자, 분모와 버전을 확인하세요."
        }
        val hours = metric.fixedHours ?: input.outcomeHours
        if (metric == PrimaryMetric.NET_REVENUE_PER_USER || input.customMetric?.usesOrders == true) {
            val currency = input.revenueCurrency?.let { runCatching { java.util.Currency.getInstance(it) }.getOrNull() }
            require(currency != null && currency.defaultFractionDigits >= 0) { "주문에 기록할 통화 코드를 확인하세요." }
        } else require(input.revenueCurrency == null) { "통화는 주문 지표에만 사용합니다." }
        require(metric == PrimaryMetric.CONVERSION_RATE ||
            (input.sampleDesign == null && !input.cupedEnabled && input.segments.isEmpty())) {
            "전환율 전용 분석 옵션은 전환율 주 지표에서만 사용할 수 있습니다."
        }
        val groups = experiment.variants.filter { it.weight > 0 }
        require(groups.size in 2..8 && groups.any { it.name == input.controlVariant }) { "양수 가중치 변형 2–8개와 유효한 대조군이 필요합니다." }
        require((metric.fixedHours != null || hours in 1..720) && input.latenessHours in 0..168) { "관측 기간은 1–720시간, 지연 허용은 0–168시간입니다." }
        require(input.segments.size <= 5 && input.segments.all { (key, values) ->
            key.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}")) && values.size in 1..20 && values.distinct().size == values.size &&
                values.all { it.isNotBlank() && it.length <= 64 && it == it.trim() }
        }) { "세그먼트는 최대 5개이며 각각 고유한 값 1–20개를 사전 등록하세요." }
        val now = LocalDateTime.now(ZoneOffset.UTC)
        require(input.cupedEnabled == (input.baselineCutoff != null)) { "CUPED를 사용하면 사전 데이터 마감 시각이 필요합니다." }
        require(if (input.cupedEnabled) !input.baselineMetric.isNullOrBlank() && input.baselineMetric.length <= 255 else input.baselineMetric == null) { "CUPED 사전 지표의 이름과 관측 구간을 설명하세요 (최대 255자)." }
        input.baselineCutoff?.let { require(it <= now && it.toInstant(ZoneOffset.UTC).epochSecond >= 1 && it.nano % 1000 == 0) { "사전 데이터 마감 시각은 1970-01-01T00:00:01 UTC 이후부터 현재까지이며 소수점은 최대 6자리입니다." } }
        val design = input.sampleDesign?.let { calculateSampleDesign(it, groups.map { group -> group.name to group.weight },
            input.controlVariant, input.outcomeHours, input.latenessHours) }
        val plan = plans.saveAndFlush(AnalysisPlanEntity(id, input.controlVariant, hours, input.latenessHours,
            mapper.writeValueAsString(input.segments), input.cupedEnabled, input.baselineCutoff, now, input.baselineMetric, design?.let(mapper::writeValueAsString), metric, input.revenueCurrency, input.direction, input.customMetric))
        // Lock the statistical design immediately; start/pause and traffic expansion remain available.
        experiment.configurationLocked = true
        changes.save(ExperimentChangeEntity(experimentId = id, experimentKey = experiment.key, action = "ANALYSIS_PLAN",
            beforeSnapshot = null, afterSnapshot = mapper.writeValueAsString(mapOf("primaryMetric" to input.primaryMetric, "customMetric" to input.customMetric, "direction" to input.direction, "controlVariant" to input.controlVariant, "outcomeHours" to hours, "revenueCurrency" to input.revenueCurrency,
                "latenessHours" to input.latenessHours, "segments" to input.segments, "cupedEnabled" to input.cupedEnabled,
                "baselineCutoff" to input.baselineCutoff?.toString(), "baselineMetric" to input.baselineMetric, "sampleDesign" to design)),
            actor = SecurityContextHolder.getContext().authentication?.name ?: "system"))
        return plan
    }

    private fun validateDraft(experiment: ExperimentEntity, id: Long) {
        require(experiment.status == ExperimentStatus.DRAFT && !experiment.configurationLocked && !impressions.existsByExperimentKey(experiment.key)) {
            "분석 계획은 최초 시작·예약·노출 이전에만 만들 수 있습니다."
        }
        require(!plans.existsById(id)) { "이미 고정된 분석 계획입니다. 변경하려면 새 실험을 만드세요." }
    }
}
