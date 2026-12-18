package io.github.silbaram.prism.admin.controller

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.admin.exception.AdminValidationException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.security.AdminDeployment
import io.github.silbaram.prism.admin.security.DeploymentStage
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.admin.service.dto.*
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*

/** Explicit allowlist. Runtime state, accounts and credentials never cross installations. */
private data class Blueprint(
    val project: String, val source: DeploymentStage, val key: String, val description: String, val goal: String,
    val variants: List<VariantDto>, val traffic: Int, val sticky: Boolean,
    val guardrails: Set<String>, val targeting: List<String>, val featureKey: String?
)

@Controller
@RequestMapping("/admin/environments")
class EnvironmentController(private val deployment: AdminDeployment, private val service: ExperimentService,
                            private val features: FeatureDefinitionService, private val project: ProjectScope) {
    private val mapper = jacksonObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @GetMapping
    fun index(@RequestParam(required = false) experimentId: Long?, model: Model): String {
        model.addAttribute("destinations", deployment.links)
        if (experimentId != null) {
            val exp = service.getExperimentById(experimentId)
            val draft = Blueprint(project.key, deployment.environment, exp.key, exp.description, exp.goalEventName,
                exp.variants.map { VariantDto(it.name, it.weight, it.settingsJson.orEmpty()) },
                exp.trafficAllocation, exp.stickyBucketing, exp.guardrailEventNames,
                exp.targetingRules.map { it.expression }, exp.featureKey)
            model.addAttribute("blueprint", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(draft))
        }
        return "experiment/environments"
    }

    @PostMapping("/import")
    fun importDraft(@RequestParam key: String, @RequestParam blueprint: String): String {
        requireValidInput(blueprint.length in 1..262144) { "설정은 262,144자 이하여야 합니다." }
        val draft = try { mapper.readValue<Blueprint>(blueprint) }
        catch (_: com.fasterxml.jackson.core.JsonProcessingException) { throw AdminValidationException("이관할 실험 설정 JSON을 확인하세요.") }
        requireValidInput(draft.project == project.key) { "같은 프로젝트의 환경에서 내보낸 설정만 가져올 수 있습니다." }
        requireValidInput(draft.variants.size in 2..256 && draft.targeting.size <= 100 &&
            draft.variants.all { it.settingsJson.length <= FeatureSettings.MAX_JSON_LENGTH }) { "이관할 변형과 대상 범위를 확인하세요." }
        draft.featureKey?.let { key ->
            val fields = features.fields(key)
            requireValidInput(draft.variants.all { FeatureSettings.readValues(it.settingsJson).keys == fields.keys }) {
                "대상 환경의 기능 설정 항목이 다릅니다. 기능 키 정의를 확인하세요."
            }
        }
        val experiment = service.createExperiment(ExperimentCreateDto(key, draft.description, draft.goal,
            draft.variants, draft.targeting.map(::TargetingRuleDto), draft.traffic, guardrailEventNames = draft.guardrails,
            stickyBucketing = draft.sticky, featureKey = draft.featureKey))
        return "redirect:/admin/experiments/${experiment.id}/preflight"
    }
}
