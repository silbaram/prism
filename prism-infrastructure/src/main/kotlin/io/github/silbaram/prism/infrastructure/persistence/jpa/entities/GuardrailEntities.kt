package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.math.BigDecimal
import java.time.LocalDateTime

@Embeddable
data class GuardrailAutomation(
    @Column(name = "guardrail_minutes") val minutes: Int,
    @Column(name = "guardrail_steps", length = 64) val steps: String,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "guardrail_stage_at", columnDefinition = "DATETIME(6)") val stageAt: LocalDateTime
) {
    fun next(current: Int): Int? = if (steps.isEmpty()) null else
        steps.split(',').map(String::toInt).firstOrNull { it > current }
}

@Entity
@Table(name = "guardrail_rules", uniqueConstraints = [UniqueConstraint(columnNames = ["experiment_id", "event_name"])])
class GuardrailRuleEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "experiment_id")
    @OnDelete(action = OnDeleteAction.CASCADE) val experiment: ExperimentEntity,
    @Column(name = "event_name", nullable = false) val eventName: String,
    @Column(name = "control_variant", nullable = false) var controlVariant: String,
    @Column(name = "minimum_users", nullable = false) var minimumUsers: Long,
    @Column(name = "threshold_points", nullable = false, precision = 5, scale = 2) var thresholdPoints: BigDecimal,
    @Column(nullable = false, length = 120) var recipient: String,
    @Column(nullable = false) var enabled: Boolean,
    @Version var version: Long = 0
)

@Entity
@org.hibernate.annotations.DynamicUpdate
@Table(name = "guardrail_alerts", indexes = [
    Index(columnList = "rule_id,closed_at"), Index(columnList = "delivered_at,next_attempt_at,id")
])
class GuardrailAlertEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "rule_id")
    @OnDelete(action = OnDeleteAction.CASCADE) val rule: GuardrailRuleEntity,
    @Column(nullable = false) val variant: String,
    @Column(name = "control_variant", nullable = false) val controlVariant: String,
    @Column(name = "control_users", nullable = false) val controlUsers: Long,
    @Column(name = "control_exposed", nullable = false) val controlExposed: Long,
    @Column(name = "variant_users", nullable = false) val variantUsers: Long,
    @Column(name = "variant_exposed", nullable = false) val variantExposed: Long,
    @Column(name = "threshold_points", nullable = false, precision = 5, scale = 2) val thresholdPoints: BigDecimal,
    @Column(name = "minimum_users", nullable = false) val minimumUsers: Long,
    @Column(nullable = false, length = 120) val recipient: String,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "opened_at", columnDefinition = "DATETIME(6)", nullable = false) val openedAt: LocalDateTime,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "stage_since", columnDefinition = "DATETIME(6)") val stageSince: LocalDateTime? = null,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "closed_at", columnDefinition = "DATETIME(6)") var closedAt: LocalDateTime? = null,
    @Column(name = "close_reason", length = 30) var closeReason: String? = null,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "delivered_at", columnDefinition = "DATETIME(6)") var deliveredAt: LocalDateTime? = null,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "next_attempt_at", columnDefinition = "DATETIME(6)", nullable = false) var nextAttemptAt: LocalDateTime = openedAt,
    @Column(nullable = false) var attempts: Int = 0
) {
    fun close(reason: String, now: LocalDateTime) {
        closeReason = reason
        closedAt = now
    }
}
