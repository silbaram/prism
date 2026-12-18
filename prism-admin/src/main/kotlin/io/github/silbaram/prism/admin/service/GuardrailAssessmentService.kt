package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ConversionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailRuleRepository
import org.springframework.stereotype.Service

data class GuardrailFinding(val variant: String, val event: String, val insufficient: Boolean) {
    val message get() = if (insufficient) "$event 최소 표본 미달" else "$event 악화 기준 도달"
}

data class GuardrailAssessment(val metrics: List<ReleaseGuardrail>, val findings: List<GuardrailFinding>)

/** Called within the caller's statistics snapshot. Alert closure never substitutes for measuring the rule. */
@Service
class GuardrailAssessmentService(
    private val rules: GuardrailRuleRepository,
    private val conversions: ConversionLogRepository
) {
    fun assess(experiment: ExperimentEntity): GuardrailAssessment {
        val enabled = rules.findByExperimentIdOrderByEventName(requireNotNull(experiment.id)).filter { it.enabled }
        if (enabled.isEmpty()) return GuardrailAssessment(emptyList(), emptyList())
        val counts = GuardrailCounts(conversions.guardrailUsers(experiment.key, enabled.map { it.eventName }))
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val findings = mutableListOf<GuardrailFinding>()
        val metrics = enabled.map { rule ->
            val observations = variants.map { name ->
                val exposed = counts.exposed(name)
                if (name != rule.controlVariant) {
                    val insufficient = exposed < rule.minimumUsers || counts.exposed(rule.controlVariant) < rule.minimumUsers
                    if (insufficient || rule.breached(counts, name))
                        findings.add(GuardrailFinding(name, rule.eventName, insufficient))
                }
                GuardrailObservation(name, counts.users(rule.eventName, name), exposed)
            }
            ReleaseGuardrail(rule.eventName, rule.controlVariant, rule.minimumUsers, rule.thresholdPoints, observations)
        }
        return GuardrailAssessment(metrics, findings)
    }
}
