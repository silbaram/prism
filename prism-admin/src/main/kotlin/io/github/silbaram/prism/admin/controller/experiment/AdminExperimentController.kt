package io.github.silbaram.prism.admin.controller.experiment

import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.VisualSlot
import io.github.silbaram.prism.admin.controller.dto.ExperimentFormDto
import io.github.silbaram.prism.admin.controller.dto.ExperimentFormView
import io.github.silbaram.prism.admin.controller.dto.ExperimentListContext
import io.github.silbaram.prism.admin.exception.DuplicateExperimentKeyException
import io.github.silbaram.prism.admin.exception.InvalidVariantWeightException
import io.github.silbaram.prism.admin.service.AdvancedAnalysisService
import io.github.silbaram.prism.admin.service.ExperimentOverviewService
import io.github.silbaram.prism.admin.security.AdminDeployment
import io.github.silbaram.prism.admin.service.ExperimentApprovalService
import io.github.silbaram.prism.admin.service.FollowUpService
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ApprovalAction
import io.github.silbaram.prism.admin.service.ReleaseReviewService
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PrimaryMetric
import io.github.silbaram.prism.admin.service.AnalyticsService
import io.github.silbaram.prism.admin.service.ExperimentAiClient
import io.github.silbaram.prism.admin.service.LaunchReviewService
import io.github.silbaram.prism.admin.service.ExperimentPreflightService
import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.ResultEvidenceReader
import io.github.silbaram.prism.admin.service.ResultExplanationService
import io.github.silbaram.prism.admin.service.SampleProgressService
import io.github.silbaram.prism.admin.service.dto.ExperimentCreateDto
import io.github.silbaram.prism.admin.service.dto.ExperimentUpdateDto
import io.github.silbaram.prism.admin.service.dto.TargetingRuleDto
import io.github.silbaram.prism.admin.service.dto.VariantDto
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ReleaseDecision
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
import org.springframework.web.bind.MethodArgumentNotValidException

@Controller
@RequestMapping("/admin/experiments")
class AdminExperimentController(
    private val experimentService: ExperimentService,
    private val analyticsService: AnalyticsService,
    private val analysis: AdvancedAnalysisService,
    private val sampleProgress: SampleProgressService,
    private val resultEvidence: ResultEvidenceReader,
    private val resultExplanation: ResultExplanationService,
    private val ai: ExperimentAiClient,
    private val features: FeatureDefinitionService,
    private val reviews: ReleaseReviewService,
    private val overview: ExperimentOverviewService,
    private val deployment: AdminDeployment,
    private val approvals: ExperimentApprovalService,
    private val followUps: FollowUpService,
    private val launches: LaunchReviewService,
    private val preflight: ExperimentPreflightService
) {

    @ModelAttribute("aiStatus")
    fun aiStatus() = ai.status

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

    private fun formError(request: HttpServletRequest, messages: List<String>, status: HttpStatus = HttpStatus.BAD_REQUEST): ModelAndView {
        val id = Regex("/admin/experiments/([0-9]+)").matchEntire(request.servletPath)?.groupValues?.get(1)?.toLongOrNull()
        val entity = try { id?.let(experimentService::getExperimentById) }
        catch (_: io.github.silbaram.prism.admin.exception.ExperimentNotFoundException) {
            return ModelAndView("error/status", mapOf("errorStatus" to 404, "errorMessage" to "실험을 찾을 수 없습니다."), HttpStatus.NOT_FOUND)
        }
        val input = request.parameterMap.mapValues { it.value.firstOrNull().orEmpty() }
        return ModelAndView("experiment/form", mapOf("experiment" to formView(entity, input), "formErrors" to messages,
            "listContext" to listContext(request), "aiStatus" to aiStatus(),
            "deploymentStage" to deployment.environment, "production" to deployment.production,
            "canApprove" to deployment.approver,
            "visualSlots" to VisualSlot.entries, "featureDefinitions" to features.list()), status)
    }

    private fun formView(entity: ExperimentEntity? = null, input: Map<String, String>? = null) = ExperimentFormView.from(
        entity, entity?.id?.let(experimentService::isConfigurationLocked) ?: false, input)

    private fun ExperimentFormDto.submittedRules() = targetingRules.filter { it.expression.isNotBlank() }
        .map { TargetingRuleDto(it.expression) }

    private fun bindingErrors(result: BindingResult) = result.allErrors.map {
        if (it is org.springframework.validation.FieldError && it.isBindingFailure) "입력 형식을 확인하세요: ${it.field}"
        else it.defaultMessage ?: "실험 입력값을 확인하세요."
    }

    private fun parseTime(value: String): java.time.LocalDateTime? = try {
        value.takeIf { it.isNotBlank() }?.let(java.time.LocalDateTime::parse)
    } catch (_: java.time.format.DateTimeParseException) { throw IllegalArgumentException("시작·종료 시각은 UTC 날짜·시간 형식이어야 합니다.") }

    @ModelAttribute("visualSlots")
    fun visualSlots() = VisualSlot.entries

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
        model.addAttribute("overview", overview.forPage(experiments.content))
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

    @PostMapping("/{id}/follow-up")
    fun followUp(@PathVariable id: Long, redirect: RedirectAttributes): String {
        redirect.addFlashAttribute("followUp", followUps.suggest(id))
        return "redirect:/admin/experiments/$id#next-experiment"
    }

    @PostMapping("/{id}/follow-up/draft")
    fun draft(@PathVariable id: Long, @RequestParam hypothesis: String, redirect: RedirectAttributes): String {
        require(hypothesis.trim().length in 1..255) { "가설은 1–255자로 작성하세요." }
        require(experimentService.getExperimentById(id).status == ExperimentStatus.ENDED) { "종료된 실험을 선택하세요." }
        redirect.addFlashAttribute("suggestedHypothesis", hypothesis.trim())
        return "redirect:/admin/experiments/new?copyFrom=$id"
    }

    // 2. 실험 생성 폼 페이지
    @GetMapping("/new")
    fun createForm(@RequestParam(required = false) copyFrom: Long?,
                   @RequestParam(required = false) featureKey: String?, model: Model): String {
        require(copyFrom == null || featureKey == null) { "실험 복제와 기능 선택은 한 번에 하나씩 진행하세요." }
        val definitions = features.list()
        val draft = copyFrom?.let {
            val original = experimentService.getExperimentById(it)
            model.addAttribute("copiedKey", original.key)
            ExperimentFormView.from(original, false).copy(id = null, editVersion = "", key = "",
                description = model.getAttribute("suggestedHypothesis") as? String ?: original.description,
                status = ExperimentStatus.DRAFT, selectedStatus = "DRAFT", minimumAllocation = 0, automated = false,
                startsAt = "", endsAt = "", layerKey = "", layerStart = "", layerEnd = "")
        }
        val selected = featureKey?.let { key ->
            val feature = requireNotNull(definitions.find { it.key == key }) { "등록된 기능 키를 선택하세요." }
            formView().copy(featureKey = key, variants = listOf(
                ExperimentFormView.VariantInput("A", "50", feature.liveSettingsJson.orEmpty()),
                ExperimentFormView.VariantInput("B", "50")
            ))
        }
        model.addAttribute("experiment", draft ?: selected ?: formView())
        model.addAttribute("featureDefinitions", definitions)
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
            targetingRules = form.submittedRules(),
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
        if (request.getParameter("next") == "preflight")
            return ModelAndView("redirect:/admin/experiments/${experiment.id}/preflight")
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
    fun update(@PathVariable id: Long, @RequestParam editVersion: Long, @Valid @ModelAttribute form: ExperimentFormDto,
               binding: BindingResult, request: HttpServletRequest, redirect: RedirectAttributes): ModelAndView {
        if (binding.hasErrors()) return formError(request, bindingErrors(binding))
        val updateDto = ExperimentUpdateDto(
            key = form.key,
            description = form.description,
            goalEventName = form.goalEventName,
            status = form.status,
            variants = form.variants.map { VariantDto(it.name, it.weight, it.settingsJson) },
            targetingRules = form.submittedRules(),
            trafficAllocation = form.trafficAllocation,
            startsAt = parseTime(form.startsAt), endsAt = parseTime(form.endsAt),
            guardrailEventNames = form.guardrailEvents.lines().filter(String::isNotBlank).toSet(),
            layerKey = form.layerKey.takeIf { it.isNotBlank() }, layerStart = form.layerStart, layerEnd = form.layerEnd,
            stickyBucketing = form.stickyBucketing, featureKey = form.featureKey.takeIf { it.isNotEmpty() }
        )
        try {
            experimentService.updateExperiment(id, editVersion, updateDto)
        } catch (_: org.springframework.dao.OptimisticLockingFailureException) {
            return formError(request, listOf("실험이 변경되어 저장할 수 없습니다. 최신 설정을 불러온 뒤 변경 내용을 다시 적용하세요."), HttpStatus.CONFLICT)
        }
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
        experiment.featureKey?.let { model.addAttribute("releaseFeature", features.definition(it)) }
        return "experiment/end"
    }

    @PostMapping("/{id}/end")
    fun end(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam(defaultValue = "false") confirmed: Boolean,
            request: HttpServletRequest, redirect: RedirectAttributes): String {
        require(confirmed) { "실험 종료 확인 화면에서 다시 시도하세요." }
        experimentService.endExperiment(id, editVersion)
        redirect.addFlashAttribute("experimentNotice", "실험을 종료했습니다.")
        return "redirect:${listContext(request).keepList("/admin/experiments/$id")}"
    }

    @PostMapping("/{id}/release")
    fun release(@PathVariable id: Long, @RequestParam choice: String, @RequestParam editVersion: Long,
                @RequestParam releaseVersion: Long, @RequestParam(defaultValue = "false") endNow: Boolean,
                @RequestParam(required = false) exceptionReason: String?,
                request: HttpServletRequest, redirect: RedirectAttributes): String {
        val variantId = choice.toLongOrNull()
        val decision = when (choice) {
            "KEEP" -> ReleaseDecision.KEEP
            "DEFER" -> ReleaseDecision.DEFER
            "ROLLBACK" -> ReleaseDecision.ROLLBACK
            else -> {
                require(variantId != null && variantId > 0) { "채택할 변형이나 운영 결정을 선택하세요." }
                ReleaseDecision.ADOPT
            }
        }
        if (deployment.production && decision == ReleaseDecision.ADOPT) {
            require(!endNow) { "실험을 먼저 종료하세요." }
            approvals.request(id, editVersion, ApprovalAction.ADOPT, variantId = variantId,
                releaseVersion = releaseVersion, reason = exceptionReason)
            return "redirect:/admin/approvals"
        }
        experimentService.decideRelease(id, decision, variantId, editVersion, releaseVersion, endNow, exceptionReason)
        redirect.addFlashAttribute("experimentNotice", "운영 결정을 저장했습니다. · ${decision.label}")
        return "redirect:${listContext(request).keepList("/admin/experiments/$id")}#feature-release"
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
        redirect.addFlashAttribute("explanation", resultExplanation.explain(resultEvidence.read(id)))
        return "redirect:${listContext(request).keepList("/admin/experiments/$id")}#experiment-explanation"
    }

    @PostMapping("/{id}/start")
    fun start(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam(defaultValue = "false") reviewed: Boolean,
              @RequestParam launchVersion: String, @RequestParam(defaultValue = "false") schedule: Boolean,
              redirect: RedirectAttributes): String {
        require(reviewed) { "점검 결과와 시작 후 잠기는 항목을 확인하세요." }
        if (deployment.production) {
            val action = if (schedule) ApprovalAction.SCHEDULE else ApprovalAction.START
            approvals.request(id, editVersion, action, launchVersion = launchVersion)
            return "redirect:/admin/approvals"
        }
        experimentService.startExperiment(id, editVersion, launchVersion, schedule)
        redirect.addFlashAttribute("experimentNotice", if (schedule) "실험 시작을 예약했습니다."
            else "실험을 시작했습니다. 첫 노출과 목표 이벤트를 확인하세요.")
        return "redirect:/admin/experiments/$id"
    }

    @GetMapping("/{id}/preflight")
    fun preflightPage(@PathVariable id: Long, model: Model): String {
        val report = preflight.inspect(id)
        model.addAttribute("report", report)
        model.addAttribute("experiment", report.experiment)
        return "experiment/preflight"
    }

    private fun hasVisualPreview(experiment: ExperimentEntity, parameters: String): Boolean = try {
        val fields = FeatureSettings.fields(parameters)
        fields.values.any { it.visual != null } && experiment.variants.all { variant ->
            val json = variant.settingsJson ?: return@all false
            FeatureSettings.readValues(json) == FeatureSettings.resolve(fields, json)
        }
    } catch (_: IllegalArgumentException) {
        false // Never preview defaults for a malformed saved variant.
    }

    // 7. 실험 상세 페이지
    @GetMapping("/{id}")
    fun detail(@PathVariable id: Long, model: Model): String {
        val experiment = experimentService.getExperimentWithVariants(id)
        model.addAttribute("experiment", experiment)
        model.addAttribute("changes", experimentService.getChangeHistory(id))
        model.addAttribute("autoPaused", experiment.status == ExperimentStatus.PAUSED && experimentService.wasAutomaticallyPaused(id))
        val preparing = (experiment.status == ExperimentStatus.DRAFT || experiment.status == ExperimentStatus.SCHEDULED) &&
            !analyticsService.hasExposures(experiment.key)
        model.addAttribute("preparing", preparing)
        val feature = try {
            experiment.featureKey?.let(features::definition)
        } catch (_: IllegalArgumentException) {
            null // Keep the preflight diagnostics accessible if a definition is missing.
        }
        if (feature != null && hasVisualPreview(experiment, feature.parametersJson)) {
            model.addAttribute("visualFeature", feature)
        }
        if (preparing) {
            model.addAttribute("launch", launches.inspect(experiment))
            model.addAttribute("draftSettings", experiment.variants.associate { variant ->
                variant.name to try {
                    variant.settingsJson?.let(FeatureSettings::readValues)
                } catch (_: IllegalArgumentException) {
                    null // Preflight provides the detailed validation message.
                }
            })
            model.addAttribute("sampleProgress", sampleProgress.get(id))
            return "experiment/detail"
        }

        val results = resultEvidence.detail(experiment)
        val stats = results.raw
        model.addAttribute("stats", stats)
        if (experiment.status != ExperimentStatus.ENDED) {
            model.addAttribute("hasExposure", stats.stats.any { it.impressions > 0 })
            model.addAttribute("hasConversion", stats.stats.any { it.conversions > 0 })
            model.addAttribute("qualityAlert", experiment.guardrailEventNames.isNotEmpty() && overview.hasQualityAlert(id))
            model.addAttribute("openAlert", experiment.guardrailEventNames.isNotEmpty() && overview.hasOpenAlert(id))
        }
        val basis = results.basis
        model.addAttribute("comparisonBasis", basis)
        if (basis.primaryMetric != PrimaryMetric.CONVERSION_RATE)
            model.addAttribute("metricReport", analysis.report(id))
        else {
            model.addAttribute("sampleProgress", results.progress)
            model.addAttribute("conversionTest", results.primary.comparison)
        }
        if (experiment.status == ExperimentStatus.ENDED) {
            experiment.featureKey?.let {
                model.addAttribute("releaseFeature", feature)
                model.addAttribute("review", reviews.review(experiment, stats))
            }
        }
        return "experiment/detail"
    }
}
