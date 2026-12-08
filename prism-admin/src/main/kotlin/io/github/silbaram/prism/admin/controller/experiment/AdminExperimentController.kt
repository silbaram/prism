package io.github.silbaram.prism.admin.controller.experiment

import io.github.silbaram.prism.admin.controller.dto.ExperimentFormDto
import io.github.silbaram.prism.admin.controller.dto.ExperimentFormView
import io.github.silbaram.prism.admin.controller.dto.ExperimentListContext
import io.github.silbaram.prism.admin.exception.DuplicateExperimentKeyException
import io.github.silbaram.prism.admin.exception.InvalidVariantWeightException
import io.github.silbaram.prism.admin.service.AnalyticsService
import io.github.silbaram.prism.admin.service.ExperimentAiClient
import io.github.silbaram.prism.admin.service.ExperimentPreflightService
import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.PreflightAdviceService
import io.github.silbaram.prism.admin.service.ResultExplanationService
import io.github.silbaram.prism.admin.service.SampleProgressService
import io.github.silbaram.prism.admin.service.SavedPreflightAdvice
import io.github.silbaram.prism.admin.service.dto.ExperimentCreateDto
import io.github.silbaram.prism.admin.service.dto.ExperimentUpdateDto
import io.github.silbaram.prism.admin.service.dto.TargetingRuleDto
import io.github.silbaram.prism.admin.service.dto.VariantDto
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.validation.BindingResult
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import org.springframework.web.servlet.view.RedirectView
import org.springframework.web.bind.MethodArgumentNotValidException

private const val PREFLIGHT_ADVICE = "prism.preflightAdvice"

@Controller
@RequestMapping("/admin/experiments")
class AdminExperimentController(
    private val experimentService: ExperimentService,
    private val analyticsService: AnalyticsService,
    private val sampleProgress: SampleProgressService,
    private val resultExplanation: ResultExplanationService,
    private val ai: ExperimentAiClient,
    private val features: FeatureDefinitionService,
    private val preflight: ExperimentPreflightService,
    private val preflightAdvice: PreflightAdviceService
) {

    @ModelAttribute("aiProvider")
    fun aiProvider(): String = ai.providerLabel.orEmpty().takeIf { ai.configured }.orEmpty()

    @ModelAttribute("listContext")
    fun listContext(request: HttpServletRequest): ExperimentListContext = ExperimentListContext(
        page = request.getParameter("listPage")?.toIntOrNull(),
        size = request.getParameter("listSize")?.toIntOrNull(),
        keyword = request.getParameter("listKeyword"),
        status = ExperimentStatus.entries.firstOrNull { it.name == request.getParameter("listStatus") }
    )

    @InitBinder
    fun validateCollectionFields(request: org.springframework.web.context.request.WebRequest) {
        // Validate before constructor binding: sparse/out-of-range list indices can throw
        // framework indexing exceptions before a BindingResult can be produced.
        for ((collection, fields, limit) in listOf(
            Triple("variants", "name|weight|settingsJson", 256), Triple("targetingRules", "expression", 100)
        )) {
            val pattern = Regex("$collection\\[(0|[1-9][0-9]*)]\\.($fields)")
            val indices = request.parameterMap.keys.filter { it.startsWith("$collection[") }.map { name ->
                val index = pattern.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
                require(index != null && index in 0 until limit) { "변형·타겟팅 입력 번호와 개수를 확인하세요." }
                index
            }.toSortedSet()
            require(indices.withIndex().all { (expected, actual) -> expected == actual }) {
                "변형·타겟팅 입력 번호는 0부터 연속되어야 합니다."
            }
        }
    }

    @ExceptionHandler(IllegalArgumentException::class, InvalidVariantWeightException::class, DuplicateExperimentKeyException::class,
        MethodArgumentNotValidException::class)
    fun invalidExperiment(exception: Exception, request: HttpServletRequest): ModelAndView {
        val message = if (exception is MethodArgumentNotValidException) "입력 형식과 필수 항목을 확인하세요."
            else exception.message ?: "실험 입력값을 확인하세요."
        if (request.method == "POST" && Regex("/admin/experiments(?:/[0-9]+)?").matches(request.servletPath)) {
            return formError(request, listOf(message))
        }
        return ModelAndView("error/status", mapOf("errorStatus" to 400, "errorMessage" to message), HttpStatus.BAD_REQUEST)
    }

    private fun formError(request: HttpServletRequest, messages: List<String>): ModelAndView {
        val id = Regex("/admin/experiments/([0-9]+)").matchEntire(request.servletPath)?.groupValues?.get(1)?.toLongOrNull()
        val entity = try { id?.let(experimentService::getExperimentById) ?: ExperimentEntity(key = "", description = "") }
        catch (_: io.github.silbaram.prism.admin.exception.ExperimentNotFoundException) {
            return ModelAndView("error/status", mapOf("errorStatus" to 404, "errorMessage" to "실험을 찾을 수 없습니다."), HttpStatus.NOT_FOUND)
        }
        val input = request.parameterMap.mapValues { it.value.firstOrNull().orEmpty() }
        return ModelAndView("experiment/form", mapOf("experiment" to formView(entity, input), "formErrors" to messages,
            "listContext" to listContext(request), "aiProvider" to aiProvider(),
            "featureDefinitions" to features.list(), "sampleDesignRequested" to (input["next"] == "sample-design")), HttpStatus.BAD_REQUEST)
    }

    private fun formView(entity: ExperimentEntity, input: Map<String, String>? = null) = ExperimentFormView.from(
        entity, entity.id?.let(experimentService::isConfigurationLocked) ?: false, input)

    private fun bindingErrors(result: BindingResult) = result.allErrors.map {
        if (it is org.springframework.validation.FieldError && it.isBindingFailure) "입력 형식을 확인하세요: ${it.field}"
        else it.defaultMessage ?: "실험 입력값을 확인하세요."
    }

    private fun parseTime(value: String): java.time.LocalDateTime? = try {
        value.takeIf { it.isNotBlank() }?.let(java.time.LocalDateTime::parse)
    } catch (_: java.time.format.DateTimeParseException) { throw IllegalArgumentException("시작·종료 시각은 UTC 날짜·시간 형식이어야 합니다.") }

    // 1. 실험 목록 페이지 (페이지네이션 및 검색 기능 포함)
    @GetMapping
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "10") size: Int,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) status: ExperimentStatus?,
        model: Model,
        redirect: RedirectAttributes
    ): String {
        require(page >= 0 && size in 1..100) { "페이지 번호는 0 이상, 페이지 크기는 1–100이어야 합니다." }
        val pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"))
        val experiments = experimentService.searchExperiments(keyword, status, pageable)
        val context = ExperimentListContext(page, size, keyword, status)
        if (page > 0 && page >= experiments.totalPages) {
            model.getAttribute("experimentNotice")?.let { redirect.addFlashAttribute("experimentNotice", it) }
            return "redirect:${context.copy(page = (experiments.totalPages - 1).coerceAtLeast(0)).listUrl()}"
        }

        model.addAttribute("experiments", experiments)
        model.addAttribute("keyword", keyword ?: "")
        model.addAttribute("status", status)
        model.addAttribute("listContext", context)
        val statusCounts = experimentService.countByStatus()
        model.addAttribute("totalExperiments", statusCounts.values.sum())
        model.addAttribute("activeExperiments", statusCounts[ExperimentStatus.ACTIVE] ?: 0)
        model.addAttribute("draftExperiments", statusCounts[ExperimentStatus.DRAFT] ?: 0)
        model.addAttribute("endedExperiments", statusCounts[ExperimentStatus.ENDED] ?: 0)
        return "experiment/list"
    }

    // 2. 실험 생성 폼 페이지
    @GetMapping("/new")
    fun createForm(model: Model): String {
        model.addAttribute("experiment", formView(ExperimentEntity(key = "", description = "")))
        model.addAttribute("featureDefinitions", features.list())
        return "experiment/form"
    }

    // 3. 실험 저장 처리
    @PostMapping
    fun save(@Valid @ModelAttribute form: ExperimentFormDto, binding: BindingResult, request: HttpServletRequest,
             redirect: RedirectAttributes): ModelAndView {
        if (binding.hasErrors()) return formError(request, bindingErrors(binding))
        require(form.status == ExperimentStatus.DRAFT) { "새 실험은 DRAFT로 생성한 뒤 수정 화면에서 시작·예약하세요." }
        val designNext = request.getParameter("next") == "sample-design"
        if (designNext && (form.description.isBlank() || form.variants.count { it.weight > 0 } != 2)) {
            return formError(request, listOf("표본 설계로 이동하려면 가설을 설명에 반영하고 비중이 0%보다 큰 변형을 두 개 지정하세요."))
        }
        val createDto = ExperimentCreateDto(
            key = form.key,
            description = form.description,
            goalEventName = form.goalEventName,
            variants = form.variants.map { VariantDto(it.name, it.weight, it.settingsJson) },
            targetingRules = form.targetingRules.map { TargetingRuleDto(it.expression) },
            trafficAllocation = form.trafficAllocation,
            startsAt = parseTime(form.startsAt), endsAt = parseTime(form.endsAt),
            guardrailEventNames = form.guardrailEvents.lines().filter(String::isNotBlank).toSet(),
            layerKey = form.layerKey.takeIf { it.isNotBlank() }, layerStart = form.layerStart, layerEnd = form.layerEnd,
            stickyBucketing = form.stickyBucketing, featureKey = form.featureKey.takeIf { it.isNotEmpty() }
        )
        val experiment = experimentService.createExperiment(createDto)
        if (designNext) {
            redirect.addFlashAttribute("draftHypothesis", form.description)
            return ModelAndView("redirect:/admin/experiments/${experiment.id}/analysis#sample-design-inputs")
        }
        return ModelAndView("redirect:/admin/experiments")
    }

    // 4. 실험 수정 폼 페이지
    @GetMapping("/{id}/edit")
    fun editForm(@PathVariable id: Long, model: Model): String {
        val experiment = experimentService.getExperimentById(id)
        model.addAttribute("experiment", formView(experiment))
        model.addAttribute("featureDefinitions", features.list())
        return "experiment/form"
    }

    // 5. 실험 수정 처리
    @PostMapping("/{id}")
    fun update(@PathVariable id: Long, @Valid @ModelAttribute form: ExperimentFormDto,
               binding: BindingResult, request: HttpServletRequest, redirect: RedirectAttributes): ModelAndView {
        if (binding.hasErrors()) return formError(request, bindingErrors(binding))
        val updateDto = ExperimentUpdateDto(
            key = form.key,
            description = form.description,
            goalEventName = form.goalEventName,
            status = form.status,
            variants = form.variants.map { VariantDto(it.name, it.weight, it.settingsJson) },
            targetingRules = form.targetingRules.map { TargetingRuleDto(it.expression) },
            trafficAllocation = form.trafficAllocation,
            startsAt = parseTime(form.startsAt), endsAt = parseTime(form.endsAt),
            guardrailEventNames = form.guardrailEvents.lines().filter(String::isNotBlank).toSet(),
            layerKey = form.layerKey.takeIf { it.isNotBlank() }, layerStart = form.layerStart, layerEnd = form.layerEnd,
            stickyBucketing = form.stickyBucketing, featureKey = form.featureKey.takeIf { it.isNotEmpty() }
        )
        experimentService.updateExperiment(id, updateDto)
        redirect.addFlashAttribute("experimentNotice", "실험 설정을 저장했습니다.")
        return ModelAndView("redirect:${listContext(request).listUrl()}")
    }

    @GetMapping("/{id}/end")
    fun confirmEnd(@PathVariable id: Long, request: HttpServletRequest, model: Model, redirect: RedirectAttributes): String {
        val experiment = experimentService.getExperimentById(id)
        if (experiment.status == ExperimentStatus.ENDED) {
            redirect.addFlashAttribute("experimentNotice", "이미 종료된 실험입니다.")
            return "redirect:${listContext(request).keepList("/admin/experiments/$id")}"
        }
        model.addAttribute("experiment", experiment)
        return "experiment/end"
    }

    @PostMapping("/{id}/end")
    fun end(@PathVariable id: Long, @RequestParam(defaultValue = "false") confirmed: Boolean,
            request: HttpServletRequest, redirect: RedirectAttributes): String {
        require(confirmed) { "실험 종료 확인 화면에서 다시 시도하세요." }
        experimentService.endExperiment(id)
        redirect.addFlashAttribute("experimentNotice", "실험을 종료했습니다.")
        return "redirect:${listContext(request).keepList("/admin/experiments/$id")}"
    }

    // 6. 실험 삭제 처리
    @PostMapping("/{id}/delete")
    fun delete(@PathVariable id: Long): String {
        experimentService.deleteExperiment(id)
        return "redirect:/admin/experiments"
    }

    @GetMapping("/{id}/events")
    fun events(@PathVariable id: Long, @RequestParam(required = false) eventName: String?, model: Model): String {
        val experiment = experimentService.getExperimentById(id)
        model.addAttribute("experiment", experiment)
        model.addAttribute("selectedEvent", eventName.orEmpty())
        model.addAttribute("events", analyticsService.getEventStats(experiment.key, eventName?.takeUnless { it.isEmpty() }))
        return "experiment/events"
    }

    @PostMapping("/{id}/explanation")
    fun explainResults(@PathVariable id: Long, request: HttpServletRequest, redirect: RedirectAttributes): String {
        val experiment = experimentService.getExperimentById(id)
        val stats = analyticsService.getExperimentStats(experiment.key)
        redirect.addFlashAttribute("explanation", resultExplanation.explain(stats, sampleProgress.get(id),
            experiment.guardrailEventNames.isNotEmpty()))
        return "redirect:${listContext(request).keepList("/admin/experiments/$id")}#experiment-explanation"
    }

    @GetMapping("/{id}/preflight")
    fun preflightPage(@PathVariable id: Long, request: HttpServletRequest, model: Model): String {
        val report = preflight.inspect(id)
        model.addAttribute("report", report)
        model.addAttribute("experiment", report.experiment)
        model.addAttribute("canPrioritize", preflightAdvice.configured && report.pending.size > 1)
        val saved = request.getSession(false)?.getAttribute(PREFLIGHT_ADVICE) as? SavedPreflightAdvice
        model.addAttribute("advice", saved?.restore(id, report))
        return "experiment/preflight"
    }

    @PostMapping("/{id}/preflight")
    fun explainPreflight(@PathVariable id: Long, request: HttpServletRequest): RedirectView {
        val advice = preflightAdvice.recommend(id, preflight.inspect(id))
        request.getSession().setAttribute(PREFLIGHT_ADVICE, advice)
        val url = listContext(request).keepList("/admin/experiments/$id/preflight") + "#preflight-advice-title"
        return RedirectView(url, true).apply {
            setStatusCode(HttpStatus.SEE_OTHER)
            setExposeModelAttributes(false)
        }
    }

    // 7. 실험 상세 페이지
    @GetMapping("/{id}")
    fun detail(@PathVariable id: Long, model: Model): String {
        val experiment = experimentService.getExperimentById(id)
        val stats = analyticsService.getExperimentStats(experiment.key)

        model.addAttribute("experiment", experiment)
        model.addAttribute("stats", stats)
        model.addAttribute("sampleProgress", sampleProgress.get(id))
        model.addAttribute("changes", experimentService.getChangeHistory(id))
        return "experiment/detail"
    }
}
