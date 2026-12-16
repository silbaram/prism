package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.exception.requireValidInput as require
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.admin.service.BriefFinding
import io.github.silbaram.prism.admin.service.FrontendAi
import io.github.silbaram.prism.admin.service.FrontendBriefReviewService
import io.github.silbaram.prism.admin.service.FrontendSuggestionService
import io.github.silbaram.prism.admin.service.SdkGuideService
import io.github.silbaram.prism.admin.service.ImplementationChecklistService
import io.github.silbaram.prism.admin.service.AnalysisPlanService
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.security.Principal
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import org.springframework.boot.info.BuildProperties
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*

@Controller
@RequestMapping("/admin/experiments/{id}/integration")
class SdkGuideController(private val experiments: ExperimentService, private val guide: SdkGuideService,
                         private val build: BuildProperties, private val features: FeatureDefinitionService,
                         private val implementation: ImplementationChecklistService, private val plans: AnalysisPlanService,
                         private val suggestions: FrontendSuggestionService, private val reviews: FrontendBriefReviewService) {
    @GetMapping
    fun index(@PathVariable id: Long, @RequestParam(required = false) eventName: String?,
              @RequestParam(defaultValue = "false") checklist: Boolean, model: Model): String {
        val experiment = experiments.getExperimentWithVariants(id)
        if (model.getAttribute("canManageExperiments") == true) {
            val control = plans.controlVariant(id)
            model.addAttribute("briefControl", control ?: experiment.variants.firstOrNull { it.weight > 0 }?.name)
            model.addAttribute("briefPlanned", control != null)
            if (checklist) model.addAttribute("implementation", implementation.inspect(id, experiment.editVersion))
        }
        val selected = eventName ?: experiment.goalEventName
        require(selected.isEmpty() || (selected.isNotBlank() && selected.length <= 255)) { "이벤트 이름은 1–255자여야 합니다." }
        model.addAttribute("experiment", experiment)
        model.addAttribute("eventName", selected)
        model.addAttribute("sdkVersion", build.version)
        model.addAttribute("aiStatus", suggestions.status)
        model.addAttribute("supportsSuggestions", suggestions.status.ready && FrontendAi.supports(experiment))
        val feature = experiment.featureKey
        val defaults = feature?.let { features.fields(it).mapValues { field -> field.value.defaultValue } }
        model.addAttribute("briefDefaults", defaults?.let { FeatureSettings.write(it) })
        val examples = selected.takeIf(String::isNotEmpty)?.let { event ->
            if (feature == null || defaults == null) guide.examples(experiment.key, event)
            else {
                model.addAttribute("httpEvaluation", FeatureSettings.write(mapOf(
                    "userId" to "user-123", "featureKey" to feature, "defaults" to defaults
                )))
                model.addAttribute("nodeExample", guide.nodeExample(feature, event, defaults))
                guide.featureExamples(feature, event, defaults)
            }
        }
        model.addAttribute("examples", examples)
        if (experiment.status == ExperimentStatus.DRAFT || experiment.status == ExperimentStatus.SCHEDULED) {
            model.addAttribute("qaExample", guide.qaExample(experiment.key, experiment.goalEventName))
        }
        return "experiment/integration"
    }

    @PostMapping("/checklist")
    fun saveChecklist(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam checkVersion: Long,
                      @RequestParam(defaultValue = "false") implemented: Boolean,
                      @RequestParam(defaultValue = "false") fallbackVerified: Boolean,
                      principal: Principal, redirect: RedirectAttributes): String {
        implementation.save(id, editVersion, checkVersion, implemented, fallbackVerified, principal.name)
        redirect.addFlashAttribute("checksSaved", true)
        return "redirect:/admin/experiments/$id/integration?checklist=true#implementation-checklist"
    }

    // This check receives only the revision, never the text being exported.
    @PostMapping("/brief-version")
    @ResponseBody
    fun checkBriefVersion(@PathVariable id: Long, @RequestParam editVersion: Long): ResponseEntity<Void> =
        if (experiments.isCurrentVersion(id, editVersion)) ResponseEntity.noContent().build()
        else ResponseEntity.status(409).build()

    @PostMapping("/ui-suggestions")
    @ResponseBody
    fun suggest(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam screen: String,
                @RequestParam(defaultValue = "") intent: String): ResponseEntity<List<String>> =
        generate(id, editVersion) { experiment ->
            val control = if (experiment.featureKey == null) plans.controlVariant(id) else null
            suggestions.suggest(experiment, screen, intent, control)
        }

    @PostMapping("/brief-review")
    @ResponseBody
    fun review(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam screen: String,
               @RequestParam(defaultValue = "") intent: String, @RequestParam displays: String): ResponseEntity<List<BriefFinding>> =
        generate(id, editVersion) { reviews.review(it, screen, intent, displays) }

    private fun <T : Any> generate(id: Long, editVersion: Long, action: (ExperimentEntity) -> T?): ResponseEntity<T> {
        val experiment = experiments.getExperimentWithVariants(id)
        if (experiment.editVersion != editVersion) return ResponseEntity.status(409).build()
        // Keep the model call outside the read transaction. Discard stale successes and failures alike.
        val result = action(experiment)
        if (!experiments.isCurrentVersion(id, editVersion)) return ResponseEntity.status(409).build()
        if (result == null) return ResponseEntity.status(503).build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
    }
}
