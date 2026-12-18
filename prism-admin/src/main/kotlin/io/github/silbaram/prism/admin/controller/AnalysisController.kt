package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.LedgerEntryRepository
import io.github.silbaram.prism.admin.service.*
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*
import java.time.LocalDateTime
import io.github.silbaram.prism.admin.exception.requireValidInput as require
import io.github.silbaram.prism.admin.exception.AdminValidationException

data class AnalysisPlanForm(
    val controlVariant: String = "",
    val outcomeHours: Int = 24,
    val latenessHours: Int = 24,
    val segments: String = "",
    val cupedEnabled: Boolean = false,
    val baselineCutoff: String = "",
    val baselineMetric: String = "",
    val sampleDesignEnabled: Boolean = false,
    val hypothesis: String = "",
    val baselinePercent: Double? = null,
    val effectPoints: Double? = null,
    val powerPercent: Int = 80,
    val dailyUsers: Long? = null,
    val minimumDays: Int = 7,
    val primaryMetric: PrimaryMetric = PrimaryMetric.CONVERSION_RATE,
    val revenueCurrency: String = "",
    val direction: MetricDirection = MetricDirection.INCREASE,
    val metricName: String = "",
    val numerator: MetricNumerator? = null,
    val denominator: MetricDenominator? = null
) {
    fun definition(): CustomMetric? {
        if (primaryMetric != PrimaryMetric.CUSTOM) {
            require(metricName.isEmpty() && numerator == null && denominator == null) { "주 지표 유형을 확인하세요." }
            return null
        }
        return CustomMetric(metricName.trim(), numerator ?: throw AdminValidationException("분자를 선택하세요."),
            denominator ?: throw AdminValidationException("분모를 선택하세요."))
    }

    fun sampleInput() = SampleDesignInput(hypothesis, baselinePercent, effectPoints, powerPercent, dailyUsers, minimumDays)
}

@Controller @RequestMapping("/admin/experiments/{id}/analysis")
class AnalysisController(private val ledger: LedgerEntryRepository, private val service: AdvancedAnalysisService, private val plans: AnalysisPlanService,
                         private val experiments: ExperimentService, private val samples: SampleProgressService) {
    @GetMapping fun index(@PathVariable id: Long, model: Model): String = render(id, model)

    private fun render(id: Long, model: Model): String {
        val experiment = experiments.getExperimentById(id)
        val positive = experiment.variants.filter { it.weight > 0 }
        if (!model.containsAttribute("analysisForm")) {
            val draftHypothesis = model.getAttribute("draftHypothesis") as? String
            model.addAttribute("analysisForm", AnalysisPlanForm(controlVariant = positive.firstOrNull()?.name.orEmpty(),
                sampleDesignEnabled = draftHypothesis != null, hypothesis = draftHypothesis.orEmpty()))
        }
        model.addAttribute("experiment", experiment)
        model.addAttribute("ledgerPending", ledger.countPending(id))
        model.addAttribute("supportsSampleDesign", positive.size == 2)
        model.addAttribute("sampleProgress", samples.get(id))
        model.addAttribute("report", service.report(id))
        model.addAttribute("locked", experiments.isConfigurationLocked(id))
        return "experiment/analysis"
    }
    private fun parseCutoff(value: String): LocalDateTime? = try {
        value.takeIf(String::isNotBlank)?.let(LocalDateTime::parse)
    } catch (_: java.time.format.DateTimeParseException) { throw AdminValidationException("사전 데이터 마감 시각은 UTC 날짜·시간 형식이어야 합니다.") }

    @PostMapping("/plan") fun plan(@PathVariable id: Long, @ModelAttribute("analysisForm") form: AnalysisPlanForm,
        @RequestParam(defaultValue = "false") preview: Boolean, model: Model, response: HttpServletResponse): String {
        if (preview) {
            // Keep every field, including unrelated analysis settings, across a calculation.
            try {
                require(form.primaryMetric == PrimaryMetric.CONVERSION_RATE) { "표본 수 계산은 전환율 주 지표에서 사용할 수 있습니다." }
                model.addAttribute("samplePreview", plans.previewSampleDesign(id, form.sampleInput(), form.controlVariant,
                    form.outcomeHours, form.latenessHours))
            } catch (error: AdminValidationException) {
                response.status = HttpServletResponse.SC_BAD_REQUEST
                model.addAttribute("sampleError", error.message)
            }
            return render(id, model)
        }
        val lines = form.segments.lines().filter(String::isNotBlank)
        require(lines.size <= 5 && lines.all { it.count { char -> char == '=' } == 1 }) { "세그먼트는 key=value1,value2 형식으로 한 줄씩 입력하세요." }
        val entries = lines.map { it.substringBefore('=').trim() to it.substringAfter('=').split(',').map(String::trim) }
        require(entries.map { it.first }.distinct().size == entries.size) { "세그먼트 키는 중복할 수 없습니다." }
        try {
            plans.create(id, AnalysisPlanInput(form.controlVariant, form.outcomeHours, form.latenessHours, entries.toMap(),
                form.cupedEnabled, parseCutoff(form.baselineCutoff), form.baselineMetric.takeIf(String::isNotBlank),
                form.sampleInput().takeIf { form.sampleDesignEnabled }, form.primaryMetric,
                form.revenueCurrency.trim().uppercase().takeIf { it.isNotEmpty() }, form.direction, form.definition()))
        } catch (error: AdminValidationException) {
            if (form.primaryMetric != PrimaryMetric.CUSTOM) throw error
            response.status = HttpServletResponse.SC_BAD_REQUEST
            model.addAttribute("metricError", error.message)
            return render(id, model)
        }
        return "redirect:/admin/experiments/$id/analysis"
    }
}
