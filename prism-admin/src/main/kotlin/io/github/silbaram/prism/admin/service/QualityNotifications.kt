package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QualityAlertRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

data class QualityNotification(val alertId: Long, val experimentKey: String, val recipient: String,
    val summary: String, val detectedAt: String, val adminPath: String) {
    val type = "quality.blocked"
}

@Component
class QualityNotifications(
    private val alerts: QualityAlertRepository, private val webhook: GuardrailWebhook,
    manager: PlatformTransactionManager, private val jdbc: JdbcTemplate,
    @param:Value("\${prism.schedule.enabled:true}") private val scheduling: Boolean
) {
    private val transaction = TransactionTemplate(manager)
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 3600000)
    fun expire() {
        if (scheduling) jdbc.update("DELETE FROM attribution_failures WHERE detected_at < ? LIMIT 10000",
            Timestamp.from(Instant.now().minusSeconds(86400)))
    }

    @Scheduled(fixedDelayString = "\${prism.guardrails.delivery-interval-ms:10000}")
    fun notifyOwners() {
        if (scheduling) deliverDue(LocalDateTime.now(ZoneOffset.UTC))
    }

    fun deliverDue(now: LocalDateTime) {
        if (!webhook.configured) return
        for (id in alerts.due(now, PageRequest.of(0, 50))) {
            try {
                val message = transaction.execute {
                    val alert = alerts.lock(id) ?: return@execute null
                    if (alert.closedAt != null || alert.deliveredAt != null || alert.nextAttemptAt > now) return@execute null
                    val retrySeconds = minOf(3600L, 30L shl minOf(alert.attempts, 7))
                    alert.nextAttemptAt = maxOf(now, LocalDateTime.now(ZoneOffset.UTC)).plusSeconds(retrySeconds)
                    alert.attempts++
                    QualityNotification(id, alert.experiment.key, alert.recipient, alert.summary,
                        alert.openedAt.toInstant(ZoneOffset.UTC).toString(), "/admin/experiments/${alert.experiment.id}/quality")
                } ?: continue
                if (webhook.deliver(message)) {
                    transaction.executeWithoutResult { alerts.lock(id)?.deliveredAt = LocalDateTime.now(ZoneOffset.UTC) }
                } else log.warn("Quality notification {} will be retried", id)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (error: Exception) {
                log.warn("Quality notification {} failed: {}", id, error.javaClass.simpleName)
            }
        }
    }
}
