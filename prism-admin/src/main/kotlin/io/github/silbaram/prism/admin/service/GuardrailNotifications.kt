package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailAlertRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailRuleRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset

internal fun guardrailAlertPath(experimentId: Long, alertId: Long) =
    "/admin/experiments/$experimentId/guardrails?alertId=$alertId#alert-$alertId"

data class GuardrailNotification(val alertId: Long, val experimentKey: String, val eventName: String,
    val recipient: String, val variant: String, val controlVariant: String, val minimumUsers: Long,
    val thresholdPoints: BigDecimal, val controlUsers: Long, val controlExposed: Long,
    val variantUsers: Long, val variantExposed: Long, val detectedAt: String, val adminPath: String,
    val stageSince: String? = null) {
    val type = "guardrail.breached"
}

@Component
class GuardrailWebhook(
    @param:Value("\${prism.guardrails.webhook-url:}") private val url: String,
    @param:Value("\${prism.guardrails.webhook-token:}") private val token: String,
    @param:Value("\${prism.guardrails.webhook-format:generic}") private val format: String = "generic",
    @param:Value("\${prism.guardrails.admin-base-url:}") private val adminBaseUrl: String = "",
    private val project: ProjectScope = ProjectScope()
) {
    init { require(format in setOf("generic", "slack")) { "Guardrail webhook format must be generic or slack" } }
    val slack get() = format == "slack"
    val configured get() = url.isNotBlank()
    fun acceptsRecipient(recipient: String) = !slack || SLACK_MEMBER.matches(recipient)
    private val json = jacksonObjectMapper()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    fun deliver(alert: GuardrailNotification): Boolean {
        require(acceptsRecipient(alert.recipient))
        val payload: Any = if (slack) slackMessage(alert) else alert
        return post(payload, "prism-guardrail-${project.installationScope}-${alert.alertId}")
    }

    fun deliver(alert: QualityNotification): Boolean {
        require(acceptsRecipient(alert.recipient))
        val payload = if (slack) slackBlocks("<@${alert.recipient}> 실험 데이터 품질 경보",
            "${alert.experimentKey} · ${alert.detectedAt}\n${alert.summary}", alert.adminPath) else alert
        return post(payload, "prism-quality-${project.installationScope}-${alert.alertId}")
    }

    private fun post(payload: Any, key: String): Boolean {
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json").header("Idempotency-Key", key)
        if (token.isNotBlank()) request.header("Authorization", "Bearer $token")
        val response = client.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build(),
            HttpResponse.BodyHandlers.ofInputStream())
        // A webhook acknowledges by status. On JDK 21, draining a stalled body can outlive the request timeout.
        return response.body().use { response.statusCode() in 200..299 }
    }

    private fun slackMessage(alert: GuardrailNotification): Map<String, Any> {
        val mention = "<@${alert.recipient}> 가드레일 악화 감지"
        val scope = alert.stageSince?.let { " · $it 이후 단계" }.orEmpty()
        val details = "${alert.experimentKey} · ${alert.eventName}$scope\n" +
            "${alert.controlVariant} (대조군) ${alert.controlUsers}/${alert.controlExposed}명 · " +
            "${alert.variant} ${alert.variantUsers}/${alert.variantExposed}명\n허용 폭 ${alert.thresholdPoints}%p · ${alert.detectedAt}"
        return slackBlocks(mention, details, alert.adminPath)
    }

    private fun slackBlocks(mention: String, details: String, path: String): Map<String, Any> {
        val link = if (adminBaseUrl.isBlank()) "" else " · <${adminBaseUrl.trimEnd('/')}$path|실험에서 확인>"
        return mapOf("text" to mention, "blocks" to listOf(
            mapOf("type" to "section", "text" to mapOf("type" to "mrkdwn", "text" to mention + link)),
            mapOf("type" to "section", "text" to mapOf("type" to "plain_text", "text" to details))))
    }

    private companion object { val SLACK_MEMBER = Regex("[UW][A-Z0-9]{2,32}") }
}

@Component
class GuardrailNotifications(private val rules: GuardrailRuleRepository, private val alerts: GuardrailAlertRepository,
    private val guardrails: GuardrailService, private val webhook: GuardrailWebhook, manager: PlatformTransactionManager,
    @param:Value("\${prism.schedule.enabled:true}") private val scheduling: Boolean) {
    private val transaction = TransactionTemplate(manager)
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${prism.guardrails.check-interval-ms:60000}")
    fun checkActive() {
        if (!scheduling) return
        val monitored = rules.monitoredExperiments()
        if (monitored.isEmpty()) return
        val pipeline = guardrails.pipelineObservation()
        for (experimentId in monitored) {
            try { guardrails.check(experimentId, pipeline) }
            catch (error: RuntimeException) { log.warn("Guardrail check failed for experiment {}: {}", experimentId, error.javaClass.simpleName) }
        }
    }

    @Scheduled(fixedDelayString = "\${prism.guardrails.delivery-interval-ms:10000}")
    fun notifyOwners() { if (scheduling) deliverDue() }

    fun deliverDue(now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)) {
        if (!webhook.configured) return
        for (id in alerts.due(now, PageRequest.of(0, 50))) {
            try {
                // Reserve before I/O. A crashed sender becomes retryable with the same idempotency key.
                val claimed = transaction.execute {
                    val alert = alerts.lock(id) ?: return@execute null
                    if (alert.deliveredAt != null || alert.nextAttemptAt > now) return@execute null
                    alert.attempts++
                    val retrySeconds = minOf(3600L, 30L shl minOf(alert.attempts - 1, 7))
                    alert.nextAttemptAt = maxOf(now, LocalDateTime.now(ZoneOffset.UTC)).plusSeconds(retrySeconds)
                    val rule = alert.rule
                    val experiment = rule.experiment
                    GuardrailNotification(id, experiment.key, rule.eventName, alert.recipient, alert.variant,
                        alert.controlVariant, alert.minimumUsers, alert.thresholdPoints, alert.controlUsers, alert.controlExposed,
                        alert.variantUsers, alert.variantExposed, alert.openedAt.toInstant(ZoneOffset.UTC).toString(),
                        guardrailAlertPath(experiment.id!!, id), alert.stageSince?.toInstant(ZoneOffset.UTC)?.toString())
                } ?: continue
                if (webhook.deliver(claimed)) {
                    transaction.executeWithoutResult { alerts.lock(id)?.deliveredAt = LocalDateTime.now(ZoneOffset.UTC) }
                } else log.warn("Guardrail notification {} was not accepted and will be retried", id)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (error: Exception) {
                log.warn("Guardrail notification {} failed: {}", id, error.javaClass.simpleName)
            }
        }
    }
}
