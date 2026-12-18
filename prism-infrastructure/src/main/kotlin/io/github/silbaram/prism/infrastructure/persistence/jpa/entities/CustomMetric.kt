package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated

enum class MetricNumerator(val label: String, val unit: String) {
    NET_REVENUE("순매출", ""), ITEMS("유효 주문 상품 수", "개"),
    VALID_ORDERS("유효 주문 수", "건"), EVENTS("목표 이벤트 수", "회")
}

enum class MetricDenominator(val label: String, val unit: String) {
    VALID_ORDERS("유효 주문 수", "주문"), USERS("노출 사용자 수", "명"), ACTIVE_USERS("목표 달성 사용자 수", "명")
}

/** Frozen with the experiment. Only these operations are allowed, never executable expressions. */
@Embeddable
data class CustomMetric(
    @Column(name = "metric_name", length = 60) val name: String,
    @Enumerated(EnumType.STRING) @Column(name = "metric_numerator", length = 24) val numerator: MetricNumerator,
    @Enumerated(EnumType.STRING) @Column(name = "metric_denominator", length = 24) val denominator: MetricDenominator,
    @Column(name = "metric_version") val version: Int = 1
) {
    val usesOrders get() = numerator != MetricNumerator.EVENTS
    val basisLabel get() = if (usesOrders && denominator == MetricDenominator.ACTIVE_USERS) "유효 구매자 수" else denominator.label
    val formula get() = "${numerator.label} ÷ $basisLabel · v$version"
    fun unit(currency: String?) =
        (if (numerator == MetricNumerator.NET_REVENUE) requireNotNull(currency) else numerator.unit) + "/" + denominator.unit

    fun valid() = version == 1 && name.isNotBlank() && name == name.trim() && name.length <= 60 &&
        name.none(Char::isISOControl) && (denominator != MetricDenominator.VALID_ORDERS ||
        numerator == MetricNumerator.NET_REVENUE || numerator == MetricNumerator.ITEMS)
}
