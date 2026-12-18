package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.DynamicUpdate
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.LocalDateTime

@Entity @Table(name = "attribution_failures")
class AttributionFailureEntity(
    @Id @Column(name = "payload_hash", length = 64) val payloadHash: String,
    @Column(name = "event_id", length = 36, nullable = false) val eventId: String,
    @Column(name = "experiment_key", nullable = false) val experimentKey: String,
    @Column(nullable = false) val variant: String,
    @Column(nullable = false) val missing: Boolean,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "detected_at", nullable = false) val detectedAt: LocalDateTime
)

@Entity @DynamicUpdate @Table(name = "quality_alerts")
class QualityAlertEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "experiment_id")
    @OnDelete(action = OnDeleteAction.CASCADE) val experiment: ExperimentEntity,
    @Column(nullable = false, length = 120) val recipient: String,
    @Column(nullable = false, columnDefinition = "TEXT") val summary: String,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "opened_at", nullable = false) val openedAt: LocalDateTime,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "closed_at") var closedAt: LocalDateTime? = null,
    @Column(name = "close_reason", length = 40) var closeReason: String? = null,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "next_attempt_at", nullable = false) var nextAttemptAt: LocalDateTime = openedAt,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "delivered_at") var deliveredAt: LocalDateTime? = null,
    @Column(nullable = false) var attempts: Int = 0
)
