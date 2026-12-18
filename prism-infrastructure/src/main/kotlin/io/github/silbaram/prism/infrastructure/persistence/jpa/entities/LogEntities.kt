package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import java.time.LocalDateTime
import java.time.ZoneOffset

@Entity
@Table(name = "log_impression")
class ImpressionLogEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    val experimentKey: String,

    @Column(nullable = false)
    val variant: String,

    @Column(nullable = false)
    val userId: String,

    @Column(nullable = false)
    @Convert(converter = UtcLogTimestampConverter::class)
    val timestamp: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC),

    @Column(name = "event_id", length = 36, unique = true)
    val eventId: String? = null,

    @org.hibernate.annotations.ColumnDefault("CURRENT_TIMESTAMP(6)")
    @Column(name = "received_at", nullable = false, insertable = false, updatable = false)
    @Convert(converter = UtcLogTimestampConverter::class)
    val receivedAt: LocalDateTime? = null
)

@Entity
@Table(name = "log_conversion")
class ConversionLogEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    val experimentKey: String,

    @Column(nullable = false)
    val variant: String,

    @Column(nullable = false)
    val userId: String,

    @Column(nullable = false)
    val eventName: String,

    @Column(name = "impression_id", nullable = false)
    val impressionId: Long,

    @Column(nullable = false)
    @Convert(converter = UtcLogTimestampConverter::class)
    val timestamp: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC),

    @Column(name = "event_id", length = 36, unique = true)
    val eventId: String? = null,

    val amountMinor: Long? = null,
    @Column(length = 3) val currency: String? = null,
    @Column(nullable = false) var refundedMinor: Long = 0,
    @Column(name = "item_count") val itemCount: Int? = null,

    @org.hibernate.annotations.ColumnDefault("CURRENT_TIMESTAMP(6)")
    @Column(name = "received_at", nullable = false, insertable = false, updatable = false)
    @Convert(converter = UtcLogTimestampConverter::class)
    val receivedAt: LocalDateTime? = null
)

@Entity
@Table(name = "revenue_refund")
class RevenueRefundEntity(
    @Id @Column(length = 36) val eventId: String,
    @Column(nullable = false) val purchaseId: Long,
    @Column(nullable = false) val amountMinor: Long,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(nullable = false) val occurredAt: LocalDateTime
)
