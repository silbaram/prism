package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.service.*
import io.github.silbaram.prism.admin.security.AdminDeployment
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ApprovalAction
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailAlertRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailRuleRepository
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.mvc.support.RedirectAttributes

@Controller
@RequestMapping("/admin/experiments/{id}/guardrails")
class GuardrailController(private val lifecycle: ExperimentService, private val guardrails: GuardrailService,
    private val rules: GuardrailRuleRepository, private val alerts: GuardrailAlertRepository,
    private val qualityAlerts: io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QualityAlertRepository,
    private val launches: LaunchReviewService, private val approvals: ExperimentApprovalService,
    private val deployment: AdminDeployment, private val webhook: GuardrailWebhook) {

    @GetMapping
    fun page(@PathVariable id: Long, @RequestParam(required = false) event: String?,
             @RequestParam(required = false) alertId: Long?, model: Model): String {
        val experiment = lifecycle.getExperimentById(id)
        val configured = rules.findByExperimentIdOrderByEventName(id)
        val names = (experiment.guardrailEventNames + configured.map { it.eventName }).sorted()
        val linked = alertId?.let {
            alerts.findByIdAndRuleExperimentId(it, id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        }
        val selected = event ?: linked?.rule?.eventName ?: names.firstOrNull()
        requireValidInput(selected == null || selected in names) { "이 실험의 가드레일 이벤트를 선택하세요." }
        val rule = configured.find { it.eventName == selected }
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val metrics = selected?.let { guardrails.metrics(experiment, it) }.orEmpty()
        model.addAttribute("experiment", experiment)
        if (experiment.status == ExperimentStatus.ACTIVE) {
            model.addAttribute("qualityAlert", id in qualityAlerts.openExperimentIds(listOf(id)))
            model.addAttribute("review", launches.inspect(experiment))
            val policy = experiment.automation
            val next = policy?.next(experiment.trafficAllocation)
            if (policy != null && next != null) {
                val recovery = maxOf(alerts.lastRecovery(id) ?: policy.stageAt, qualityAlerts.lastRecovery(id) ?: policy.stageAt)
                model.addAttribute("earliest", maxOf(policy.stageAt, recovery).plusMinutes(policy.minutes.toLong()))
                model.addAttribute("nextStep", next)
                model.addAttribute("stageSamples", metrics.filter { it.variant in variants }.associate { it.variant to it.stageExposed })
                model.addAttribute("requiredUsers", configured.filter { it.enabled }.maxOfOrNull { it.minimumUsers })
            }
        }
        model.addAttribute("events", names)
        model.addAttribute("selected", selected)
        model.addAttribute("rule", rule)
        model.addAttribute("variants", variants)
        model.addAttribute("missingControl", rule?.controlVariant?.takeUnless { it in variants })
        model.addAttribute("metrics", metrics)
        val history = alerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id) +
            alerts.findTop30ByRuleExperimentIdAndClosedAtIsNotNullOrderByIdDesc(id)
        model.addAttribute("alerts", (history + listOfNotNull(linked)).distinctBy { it.id })
        model.addAttribute("webhookConfigured", webhook.configured)
        model.addAttribute("slack", webhook.slack)
        return "experiment/guardrails"
    }

    @PostMapping
    fun configure(@PathVariable id: Long, @ModelAttribute input: GuardrailRuleInput, redirect: RedirectAttributes): String {
        guardrails.configure(id, input)
        redirect.addAttribute("event", input.eventName)
        redirect.addFlashAttribute("notice", "감시 기준을 저장했습니다.")
        return "redirect:/admin/experiments/$id/guardrails"
    }

    @PostMapping("/automation")
    fun enable(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam minutes: Int,
               @RequestParam(defaultValue = "") steps: String, @RequestParam fingerprint: String,
               @RequestParam(defaultValue = "false") confirmed: Boolean, redirect: RedirectAttributes): String {
        requireValidInput(confirmed) { "자동 일시중지와 참여 비율 변경 범위를 확인하세요." }
        val plan = GuardrailPlan.parse(minutes, steps, fingerprint)
        if (deployment.production) {
            approvals.request(id, editVersion, ApprovalAction.AUTOMATION, automation = plan)
            return "redirect:/admin/approvals"
        }
        lifecycle.configureAutomation(id, editVersion, plan)
        redirect.addFlashAttribute("notice", "가드레일 자동화를 시작했습니다.")
        return "redirect:/admin/experiments/$id/guardrails#automation"
    }

    @PostMapping("/automation/disable")
    fun disable(@PathVariable id: Long, @RequestParam editVersion: Long, redirect: RedirectAttributes): String {
        lifecycle.configureAutomation(id, editVersion, null)
        redirect.addFlashAttribute("notice", "자동화를 해제했습니다. 현재 참여 비율과 악화 알림은 유지됩니다.")
        return "redirect:/admin/experiments/$id/guardrails#automation"
    }

    @PostMapping("/alerts/{alertId}/pause")
    fun pause(@PathVariable id: Long, @PathVariable alertId: Long, @RequestParam editVersion: Long, redirect: RedirectAttributes): String {
        requireValidInput(guardrails.pause(id, alertId, editVersion)) { "현재 악화가 확인된 알림을 선택하세요." }
        redirect.addFlashAttribute("notice", "실험을 일시중지했습니다. SDK 설정이 갱신되면 신규 배정이 중단됩니다.")
        return "redirect:${guardrailAlertPath(id, alertId)}"
    }
}
