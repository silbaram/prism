package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneOffset

data class GuardrailRuleInput(val eventName: String, val controlVariant: String, val minimumUsers: Long,
    val thresholdPoints: BigDecimal, val recipient: String, val enabled: Boolean = false, val version: Long)

data class GuardrailMetric(val variant: String, val exposedUsers: Long, val users: Long, val stageExposed: Long) {
    val cvr get() = if (exposedUsers == 0L) null else 100.0 * users / exposedUsers
}

@Service
class GuardrailService(private val experiments: ExperimentRepository, private val rules: GuardrailRuleRepository,
    private val alerts: GuardrailAlertRepository,
    private val quality: DataQualityService, private val qualityAlerts: QualityAlertRepository,
    private val monitor: PipelineMonitor,
    private val conversions: ConversionLogRepository, private val lifecycle: ExperimentService,
    private val population: PopulationService, private val webhook: GuardrailWebhook, manager: PlatformTransactionManager) {

    private val inspection = TransactionTemplate(manager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    @Transactional
    fun configure(id: Long, input: GuardrailRuleInput) {
        val experiment = locked(id)
        requireValidInput(experiment.automation == null) { "감시 기준을 변경하려면 먼저 자동화를 해제하세요." }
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

    fun pipelineObservation() = monitor.observe()

    fun check(id: Long, pipeline: PipelineObservation = pipelineObservation()) {
        // Routine monitoring must not serialize unrelated edits behind the global population lock.
        val actionDue = inspection.execute {
            experiments.findForUpdate(id)?.let { evaluate(it, utcNow(), pipeline, apply = false) }
        } ?: false
        if (actionDue) {
            // Never hold a database lock while waiting for the monitoring endpoint.
            val fresh = pipelineObservation()
            inspection.executeWithoutResult {
                population.lock()
                experiments.findForUpdate(id)?.let { evaluate(it, utcNow(), fresh, apply = true) }
            }
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun pause(id: Long, alertId: Long, editVersion: Long): Boolean {
        population.lock() // Use the same lock order as the experiment lifecycle.
        val experiment = locked(id)
        if (experiment.editVersion != editVersion) throw OptimisticLockingFailureException("Experiment changed")
        requireValidInput(experiment.status == ExperimentStatus.ACTIVE) { "진행 중인 실험만 일시중지할 수 있습니다." }
        val alert = alerts.findByIdAndRuleExperimentId(alertId, id)?.takeIf { it.closedAt == null } ?: return false
        val rule = alert.rule
        val snapshot = snapshot(experiment, listOf(rule.eventName), utcNow())
        if (snapshot.breach(rule, alert.variant) == null) {
            alert.close("악화 조건 해제", utcNow())
            return false
        }
        lifecycle.pauseExperiment(id)
        return true
    }

    fun metrics(experiment: ExperimentEntity, event: String): List<GuardrailMetric> {
        val snapshot = snapshot(experiment, listOf(event), utcNow())
        return (experiment.variants.map { it.name } + snapshot.variants).distinct().map { variant ->
            GuardrailMetric(variant, snapshot.total.exposed(variant), snapshot.total.users(event, variant),
                snapshot.stage?.exposed(variant) ?: 0L)
        }
    }

    private fun snapshot(experiment: ExperimentEntity, names: List<String>, now: LocalDateTime): GuardrailSnapshot {
        val stageAt = experiment.automation?.stageAt
        return GuardrailSnapshot(conversions.guardrailUsers(experiment.key, names, now, stageAt), stageAt != null)
    }

    private fun locked(id: Long) = experiments.findForUpdate(id) ?: throw ExperimentNotFoundException(id)

    private fun evaluate(experiment: ExperimentEntity, now: LocalDateTime, pipeline: PipelineObservation, apply: Boolean): Boolean {
        val id = experiment.id!!
        val open = alerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).associateBy { it.rule.id to it.variant }.toMutableMap()
        if (experiment.status != ExperimentStatus.ACTIVE) {
            open.values.forEach { it.close("감시 종료", now) }
            qualityAlerts.closeOpen(id, now, "감시 종료")
            return false
        }
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val monitored = rules.findByExperimentIdOrderByEventName(id).filter {
            it.enabled && it.eventName in experiment.guardrailEventNames && it.controlVariant in variants
        }
        if (monitored.isEmpty()) {
            open.values.forEach { it.close("감시 종료", now) }
            qualityAlerts.closeOpen(id, now, "감시 종료")
            return false
        }
        val policy = experiment.automation
        val names = monitored.map { it.eventName }
        val snapshot = snapshot(experiment, names, now)
        val stage = snapshot.stage
        val breaches = mutableListOf<GuardrailAlertEntity>()
        for (rule in monitored) {
            for (variant in variants) {
                if (variant == rule.controlVariant) continue
                val sample = snapshot.breach(rule, variant) ?: continue
                breaches += open.remove(rule.id to variant) ?: alerts.save(GuardrailAlertEntity(
                    rule = rule, variant = variant, controlVariant = rule.controlVariant,
                    controlUsers = sample.users(rule.eventName, rule.controlVariant), controlExposed = sample.exposed(rule.controlVariant),
                    variantUsers = sample.users(rule.eventName, variant), variantExposed = sample.exposed(variant),
                    thresholdPoints = rule.thresholdPoints, minimumUsers = rule.minimumUsers, recipient = rule.recipient,
                    openedAt = now, stageSince = if (sample === stage) policy?.stageAt else null))
            }
        }
        open.values.forEach { it.close("악화 조건 해제", now) }
        val cutoff = policy?.let { now.minusMinutes(it.minutes.toLong()) }
        val ready = policy != null && cutoff != null && policy.stageAt <= cutoff && experiment.endsAt?.isAfter(now) != false
        // A quality problem must never veto an emergency pause.
        if (ready) {
            val sustained = breaches.firstOrNull { it.openedAt <= requireNotNull(cutoff) }
            if (sustained != null) {
                if (apply) lifecycle.applyGuardrail(experiment, utcNow(), requireNotNull(sustained.id))
                return true
            }
        }
        val report = quality.inspect(experiment, now, pipeline)
        val recovered = reconcileQuality(experiment, monitored, report)
        if (!ready || stage == null || breaches.isNotEmpty() ||
            !report.canExpand || recovered || qualityAlerts.lastRecovery(id)?.isAfter(cutoff) == true) return false

        // A recovered alarm starts a new healthy interval. Never skip a stage on a late scheduler tick.
        if (policy.next(experiment.trafficAllocation) == null || open.isNotEmpty() ||
            names.toSet() != experiment.guardrailEventNames || alerts.lastRecovery(id)?.isAfter(cutoff) == true ||
            variants.any { stage.exposed(it) < monitored.maxOf { rule -> rule.minimumUsers } }) return false
        if (apply) lifecycle.applyGuardrail(experiment, utcNow(), null)
        return true
    }

    // The caller holds the experiment row lock, including when two Admin instances check concurrently.
    private fun reconcileQuality(experiment: ExperimentEntity, rules: List<GuardrailRuleEntity>, report: QualityReport): Boolean {
        val recipients = if (report.issues.isEmpty()) mutableSetOf() else rules.mapTo(mutableSetOf()) { it.recipient }
        var recovered = false
        for (alert in qualityAlerts.findByExperimentIdAndClosedAtIsNull(experiment.id!!)) {
            if (!recipients.remove(alert.recipient)) {
                alert.closedAt = report.checkedAt
                alert.closeReason = if (report.issues.isEmpty()) "진단 이상 해소" else "담당자 변경"
                recovered = true
            }
        }
        for (recipient in recipients) {
            qualityAlerts.save(QualityAlertEntity(experiment = experiment, recipient = recipient,
                summary = report.issues.joinToString(" · ").take(2000), openedAt = report.checkedAt))
        }
        return recovered
    }

    private fun utcNow() = LocalDateTime.now(ZoneOffset.UTC)
}

private class GuardrailSnapshot(private val rows: List<GuardrailUsers>, staged: Boolean) {
    val variants get() = rows.map { it.variant }
    val total = GuardrailCounts(rows)
    val stage = if (staged) GuardrailCounts(rows, GuardrailUsers::stageUsers) else null

    fun breach(rule: GuardrailRuleEntity, variant: String): GuardrailCounts? = when {
        rule.breached(total, variant) -> total
        stage != null && rule.breached(stage, variant) -> stage
        else -> null
    }
}

internal class GuardrailCounts(rows: List<GuardrailUsers>, count: (GuardrailUsers) -> Long = GuardrailUsers::users) {
    private val counts = rows.associate { (it.eventName to it.variant) to count(it) }
    fun exposed(variant: String) = counts[null to variant] ?: 0L
    fun users(event: String, variant: String) = counts[event to variant] ?: 0L
}

internal fun GuardrailRuleEntity.breached(counts: GuardrailCounts, variant: String): Boolean {
    val controlN = counts.exposed(controlVariant)
    val variantN = counts.exposed(variant)
    if (controlN < minimumUsers || variantN < minimumUsers) return false
    // Cross multiplication preserves exact percentage-point boundaries, including equality.
    val difference = counts.users(eventName, variant).toBigDecimal() * controlN.toBigDecimal() -
        counts.users(eventName, controlVariant).toBigDecimal() * variantN.toBigDecimal()
    return difference * BigDecimal(100) >= thresholdPoints * controlN.toBigDecimal() * variantN.toBigDecimal()
}
