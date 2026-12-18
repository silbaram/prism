package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.service.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailRuleRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QualityAlertRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import java.time.LocalDateTime
import java.time.ZoneOffset

@Controller
class DataQualityController(
    private val experiments: ExperimentService, private val quality: DataQualityService,
    private val monitor: PipelineMonitor, private val alerts: QualityAlertRepository,
    private val rules: GuardrailRuleRepository, private val webhook: GuardrailWebhook,
    @param:Value("\${prism.schedule.enabled:true}") private val scheduling: Boolean
) {
    @GetMapping("/admin/experiments/{id}/quality")
    fun page(@PathVariable id: Long, model: Model): String {
        val pipeline = monitor.observe()
        val experiment = experiments.getExperimentWithVariants(id)
        val report = quality.inspect(experiment, LocalDateTime.now(ZoneOffset.UTC), pipeline)
        val policy = experiment.automation
        val recovery = alerts.lastRecovery(id)
        val expanding = policy?.next(experiment.trafficAllocation) != null
        model.addAttribute("expanding", expanding)
        model.addAttribute("experiment", experiment)
        model.addAttribute("report", report)
        model.addAttribute("history", alerts.findTop20ByExperimentIdOrderByIdDesc(id))
        model.addAttribute("scheduled", scheduling && experiment.status == ExperimentStatus.ACTIVE &&
            rules.findByExperimentIdOrderByEventName(id).any { it.enabled })
        model.addAttribute("webhook", webhook.configured)
        model.addAttribute("cooldown", if (!expanding) null else recovery?.plusMinutes(policy.minutes.toLong())?.takeIf { it > report.checkedAt })
        return "experiment/quality"
    }
}
