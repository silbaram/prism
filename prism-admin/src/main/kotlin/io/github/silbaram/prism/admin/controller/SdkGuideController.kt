package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.exception.requireValidInput as require
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.admin.service.SdkGuideService
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import org.springframework.boot.info.BuildProperties
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*

@Controller
@RequestMapping("/admin/experiments/{id}/integration")
class SdkGuideController(private val experiments: ExperimentService, private val guide: SdkGuideService,
                         private val build: BuildProperties, private val features: FeatureDefinitionService) {
    @GetMapping
    fun index(@PathVariable id: Long, @RequestParam(required = false) eventName: String?, model: Model): String {
        val experiment = experiments.getExperimentById(id)
        val selected = eventName ?: experiment.goalEventName
        require(selected.isEmpty() || (selected.isNotBlank() && selected.length <= 255)) { "이벤트 이름은 1–255자여야 합니다." }
        model.addAttribute("experiment", experiment)
        model.addAttribute("eventName", selected)
        model.addAttribute("sdkVersion", build.version)
        val examples = selected.takeIf(String::isNotEmpty)?.let { event ->
            val feature = experiment.featureKey
            if (feature == null) guide.examples(experiment.key, event)
            else {
                val defaults = features.fields(feature).mapValues { it.value.defaultValue }
                model.addAttribute("httpEvaluation", FeatureSettings.write(mapOf(
                    "userId" to "user-123", "featureKey" to feature, "defaults" to defaults
                )))
                guide.featureExamples(feature, event, defaults)
            }
        }
        model.addAttribute("examples", examples)
        if (experiment.status == ExperimentStatus.DRAFT || experiment.status == ExperimentStatus.SCHEDULED) {
            model.addAttribute("qaExample", guide.qaExample(experiment.key, experiment.goalEventName))
        }
        return "experiment/integration"
    }
}
