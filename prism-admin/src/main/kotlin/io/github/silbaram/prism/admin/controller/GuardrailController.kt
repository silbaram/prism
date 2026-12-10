package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.service.*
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
    private val analytics: AnalyticsService, private val webhook: GuardrailWebhook) {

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
        model.addAttribute("experiment", experiment)
        model.addAttribute("events", names)
        model.addAttribute("selected", selected)
        model.addAttribute("rule", rule)
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        model.addAttribute("variants", variants)
        model.addAttribute("missingControl", rule?.controlVariant?.takeUnless { it in variants })
        model.addAttribute("metrics", selected?.let { analytics.getEventStats(experiment.key, it) }.orEmpty())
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

    @PostMapping("/alerts/{alertId}/pause")
    fun pause(@PathVariable id: Long, @PathVariable alertId: Long, @RequestParam editVersion: Long, redirect: RedirectAttributes): String {
        requireValidInput(guardrails.pause(id, alertId, editVersion)) { "현재 악화가 확인된 알림을 선택하세요." }
        redirect.addFlashAttribute("notice", "실험을 일시중지했습니다. SDK 설정이 갱신되면 신규 배정이 중단됩니다.")
        return "redirect:${guardrailAlertPath(id, alertId)}"
    }
}
