package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneOffset

data class GuardrailRuleInput(val eventName: String, val controlVariant: String, val minimumUsers: Long,
    val thresholdPoints: BigDecimal, val recipient: String, val enabled: Boolean = false, val version: Long)

@Service
class GuardrailService(private val experiments: ExperimentRepository, private val rules: GuardrailRuleRepository,
    private val alerts: GuardrailAlertRepository,
    private val conversions: ConversionLogRepository, private val lifecycle: ExperimentService,
    private val population: PopulationService, private val webhook: GuardrailWebhook) {

    @Transactional
    fun configure(id: Long, input: GuardrailRuleInput) {
        val experiment = locked(id)
        val rule = rules.findByExperimentIdAndEventName(id, input.eventName)
        if (input.version != (rule?.version ?: -1L)) throw OptimisticLockingFailureException("Guardrail changed")
        requireValidInput(experiment.status != ExperimentStatus.ENDED) { "종료된 실험의 감시 기준은 변경할 수 없습니다." }
        requireValidInput(input.eventName in experiment.guardrailEventNames || (rule != null && !input.enabled)) {
            "실험에 등록된 가드레일 이벤트를 선택하세요."
        }
        val activeNames = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val keepsPreviousControl = !input.enabled && input.controlVariant == rule?.controlVariant
        requireValidInput((input.controlVariant in activeNames || keepsPreviousControl) && (!input.enabled || activeNames.size >= 2)) {
            "트래픽을 받는 대조군과 비교 변형이 필요합니다."
        }
        requireValidInput(input.minimumUsers > 0 && input.thresholdPoints.scale() in 0..2 &&
            input.thresholdPoints.signum() > 0 && input.thresholdPoints <= BigDecimal(100)) {
            "변형별 최소 표본은 1명 이상, 허용 악화 폭은 0.01–100%p로 입력하세요."
        }
        val recipient = input.recipient.trim()
        requireValidInput(recipient.length in 1..120 && recipient.none(Char::isISOControl)) { "알림 담당자 식별자를 1–120자로 입력하세요." }
        requireValidInput(!input.enabled || webhook.acceptsRecipient(recipient)) { "Slack 수신자는 U 또는 W로 시작하는 멤버 ID로 입력하세요." }
        if (rule == null) {
            rules.save(GuardrailRuleEntity(experiment = experiment, eventName = input.eventName, controlVariant = input.controlVariant,
                minimumUsers = input.minimumUsers, thresholdPoints = input.thresholdPoints, recipient = recipient, enabled = input.enabled))
            return
        }
        if (rule.controlVariant == input.controlVariant && rule.minimumUsers == input.minimumUsers &&
            rule.thresholdPoints.compareTo(input.thresholdPoints) == 0 && rule.recipient == recipient && rule.enabled == input.enabled) return
        alerts.findByRuleIdAndClosedAtIsNull(rule.id!!).forEach { it.close("감시 기준 변경", utcNow()) }
        rule.controlVariant = input.controlVariant
        rule.minimumUsers = input.minimumUsers
        rule.thresholdPoints = input.thresholdPoints
        rule.recipient = recipient
        rule.enabled = input.enabled
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun check(id: Long) {
        experiments.findForUpdate(id)?.let { evaluate(it, utcNow()) }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun pause(id: Long, alertId: Long, editVersion: Long): Boolean {
        population.lock() // Use the same lock order as the experiment lifecycle.
        val experiment = locked(id)
        if (experiment.editVersion != editVersion) throw OptimisticLockingFailureException("Experiment changed")
        requireValidInput(experiment.status == ExperimentStatus.ACTIVE) { "진행 중인 실험만 일시중지할 수 있습니다." }
        val alert = alerts.findByIdAndRuleExperimentId(alertId, id)?.takeIf { it.closedAt == null } ?: return false
        val rule = alert.rule
        val counts = counts(experiment.key, listOf(rule.eventName))
        if (!rule.breached(counts, alert.variant)) {
            alert.close("악화 조건 해제", utcNow())
            return false
        }
        lifecycle.pauseExperiment(id)
        return true
    }

    private fun locked(id: Long) = experiments.findForUpdate(id) ?: throw ExperimentNotFoundException(id)

    private fun evaluate(experiment: ExperimentEntity, now: LocalDateTime) {
        val id = experiment.id!!
        val open = alerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).associateBy { it.rule.id to it.variant }.toMutableMap()
        if (experiment.status != ExperimentStatus.ACTIVE) {
            open.values.forEach { it.close("감시 종료", now) }
            return
        }
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val monitored = rules.findByExperimentIdOrderByEventName(id).filter {
            it.enabled && it.eventName in experiment.guardrailEventNames && it.controlVariant in variants
        }
        if (monitored.isNotEmpty()) {
            val counts = counts(experiment.key, monitored.map { it.eventName })
            for (rule in monitored) {
                for (variant in variants) {
                    if (variant == rule.controlVariant || !rule.breached(counts, variant)) continue
                    if (open.remove(rule.id to variant) != null) continue
                    alerts.save(GuardrailAlertEntity(rule = rule, variant = variant, controlVariant = rule.controlVariant,
                        controlUsers = counts.users(rule.eventName, rule.controlVariant), controlExposed = counts.exposed(rule.controlVariant),
                        variantUsers = counts.users(rule.eventName, variant), variantExposed = counts.exposed(variant),
                        thresholdPoints = rule.thresholdPoints, minimumUsers = rule.minimumUsers, recipient = rule.recipient, openedAt = now))
                }
            }
        }
        open.values.forEach { it.close("악화 조건 해제", now) }
    }

    private fun counts(key: String, names: List<String>) = GuardrailCounts(conversions.guardrailUsers(key, names))

    private class GuardrailCounts(rows: List<GuardrailUsers>) {
        private val counts = rows.associate { (it.eventName to it.variant) to it.users }
        fun exposed(variant: String) = counts[null to variant] ?: 0L
        fun users(event: String, variant: String) = counts[event to variant] ?: 0L
    }

    private fun GuardrailRuleEntity.breached(counts: GuardrailCounts, variant: String): Boolean {
        val controlN = counts.exposed(controlVariant)
        val variantN = counts.exposed(variant)
        if (controlN < minimumUsers || variantN < minimumUsers) return false
        // Cross multiplication preserves exact percentage-point boundaries, including equality.
        val difference = counts.users(eventName, variant).toBigDecimal() * controlN.toBigDecimal() -
            counts.users(eventName, controlVariant).toBigDecimal() * variantN.toBigDecimal()
        return difference * BigDecimal(100) >= thresholdPoints * controlN.toBigDecimal() * variantN.toBigDecimal()
    }

    private fun utcNow() = LocalDateTime.now(ZoneOffset.UTC)
}
