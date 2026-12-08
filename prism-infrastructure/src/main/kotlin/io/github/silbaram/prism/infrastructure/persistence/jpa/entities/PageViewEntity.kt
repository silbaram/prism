package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import java.time.LocalDateTime

@Entity
@Table(name = "experiment_page_views", indexes = [
    Index(name = "idx_page_view_window", columnList = "experiment_key,occurred_at,id"),
    Index(name = "idx_page_view_user_window", columnList = "experiment_key,user_id,occurred_at,id")
])
class PageViewEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,
    @Column(name = "impression_id", nullable = false)
    val impressionId: Long,
    @Column(name = "experiment_key", nullable = false)
    val experimentKey: String,
    @Column(nullable = false)
    val variant: String,
    @Column(name = "user_id", nullable = false)
    val userId: String,
    @Column(name = "session_id", nullable = false, length = 36)
    val sessionId: String,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "occurred_at", nullable = false, columnDefinition = "DATETIME(6)")
    val occurredAt: LocalDateTime,
    @Column(nullable = false, length = 512)
    val path: String,
    @Column(name = "entry_path", length = 512)
    val entryPath: String? = null,
    @Column(name = "referrer_host", length = 253)
    val referrerHost: String? = null,
    @Column(name = "utm_source", length = 120)
    val utmSource: String? = null,
    @Column(name = "utm_medium", length = 120)
    val utmMedium: String? = null,
    @Column(name = "utm_campaign", length = 120)
    val utmCampaign: String? = null
)
