package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import java.time.LocalDateTime
import java.time.ZoneOffset

enum class MetricDirection(val label: String) {
    INCREASE("증가"), DECREASE("감소");

    fun improvement(difference: Double) = if (this == INCREASE) difference else -difference
}

enum class PrimaryMetric(val label: String, val retentionDay: Int? = null) {
    CONVERSION_RATE("전환율"),
    EVENTS_PER_USER("사용자당 횟수"),
    NET_REVENUE_PER_USER("7일 사용자당 순매출"),
    CUSTOM("사용자 정의 지표"),
    RETENTION_D1("D1 리텐션", 1),
    RETENTION_D7("D7 리텐션", 7),
    RETENTION_D30("D30 리텐션", 30);

    val fixedHours: Int? get() = if (this == NET_REVENUE_PER_USER) 168 else retentionDay?.let { (it + 1) * 24 }
    val continuous: Boolean get() = this == CUSTOM || this == EVENTS_PER_USER || this == NET_REVENUE_PER_USER
    fun windowStart(first: LocalDateTime): LocalDateTime = retentionDay?.let { first.plusDays(it.toLong()) } ?: first
    fun unit(currency: String?): String = when (this) {
        EVENTS_PER_USER -> "회"
        NET_REVENUE_PER_USER -> requireNotNull(currency)
        else -> "%"
    }
}

@Entity @Table(name = "analysis_plans")
class AnalysisPlanEntity(
    @Id @Column(name = "experiment_id") val experimentId: Long,
    @Column(name = "control_variant", nullable = false) val controlVariant: String,
    @Column(name = "outcome_hours", nullable = false) val outcomeHours: Int,
    @Column(name = "lateness_hours", nullable = false) val latenessHours: Int,
    @Column(name = "segments_json", nullable = false, columnDefinition = "TEXT") val segmentsJson: String = "{}",
    @Column(name = "cuped_enabled", nullable = false) val cupedEnabled: Boolean = false,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "baseline_cutoff") val baselineCutoff: LocalDateTime? = null,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC),
    @Column(name = "baseline_metric", length = 255) val baselineMetric: String? = null,
    @Column(name = "sample_design_json", columnDefinition = "TEXT") val sampleDesignJson: String? = null,
    @Enumerated(EnumType.STRING) @Column(name = "primary_metric", nullable = false, length = 32)
    val primaryMetric: PrimaryMetric = PrimaryMetric.CONVERSION_RATE,
    @Column(name = "revenue_currency", length = 3) val revenueCurrency: String? = null,
    @Enumerated(EnumType.STRING) @Column(name = "metric_direction", nullable = false, length = 16)
    val direction: MetricDirection = MetricDirection.INCREASE,
    @Embedded val customMetric: CustomMetric? = null
) {
    val metricLabel get() = customMetric?.name ?: primaryMetric.label
    val metricDescription get() = customMetric?.let { "${it.name} · ${it.formula} ($displayUnit)" } ?: "$metricLabel ($displayUnit)"
    val usesOrders get() = primaryMetric == PrimaryMetric.NET_REVENUE_PER_USER || customMetric?.usesOrders == true
    val displayUnit: String get() = customMetric?.unit(revenueCurrency) ?: if (primaryMetric.continuous) primaryMetric.unit(revenueCurrency) + "/명" else "%"
    val differenceUnit: String get() = if (primaryMetric.continuous) displayUnit else "%p"
}

@Entity @Table(name = "analysis_observations")
class AnalysisObservationEntity(
    @Id @Column(length = 64) val id: String,
    @Column(name = "experiment_id", nullable = false) val experimentId: Long,
    @Column(name = "user_id", nullable = false) val userId: String,
    @Column(nullable = false) val variant: String,
    @Column(name = "exposure_id", nullable = false) var exposureId: Long,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "exposed_at", nullable = false) var exposedAt: LocalDateTime,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "outcome_ends_at", nullable = false) var outcomeEndsAt: LocalDateTime,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "matures_at", nullable = false) var maturesAt: LocalDateTime,
    @Column(name = "segments_json", nullable = false, columnDefinition = "TEXT") var segmentsJson: String = "{}",
    @Column(name = "baseline_value") var baselineValue: Double? = null,
    @Column(name = "invalid_reason", length = 64) var invalidReason: String? = null,
    @Column(name = "outcome_value") var outcomeValue: Long? = null,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "finalized_at") var finalizedAt: LocalDateTime? = null,
    @Convert(converter = UtcLogTimestampConverter::class) @Column(name = "finalization_retry_at") var finalizationRetryAt: LocalDateTime? = null,
    @Column(name = "finalization_attempts", nullable = false) var finalizationAttempts: Int = 0,
    @Column(name = "outcome_denominator") var outcomeDenominator: Long? = null
)
