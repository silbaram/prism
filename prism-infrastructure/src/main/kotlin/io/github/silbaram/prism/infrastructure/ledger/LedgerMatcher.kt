package io.github.silbaram.prism.infrastructure.ledger

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.stereotype.Service
import java.time.ZoneOffset

enum class LedgerMatch(val label: String) {
    MATCH("일치"), MISSING("미반영"), WAIT_EXPOSURE("노출 대기"), WAIT_PURCHASE("구매 대기"),
    CONFLICT("거래 정보 불일치"), INVALID_LINK("귀속 또는 시각 오류"), OVER_REFUND("환불 한도 초과"),
    PLAN_CURRENCY("분석 계획 통화 불일치"), PLAN_ITEMS("필수 상품 수 누락");

    val blocked get() = when (this) {
        MATCH, MISSING, WAIT_EXPOSURE, WAIT_PURCHASE -> false
        CONFLICT, INVALID_LINK, OVER_REFUND, PLAN_CURRENCY, PLAN_ITEMS -> true
    }
}

// Internal only. The Admin view receives counts, monetary values and line numbers.
data class LedgerCheck(val row: LedgerEntry, val result: LedgerMatch, val exposure: ImpressionLogEntity?,
                       val configVersion: String?, val recordedMinor: Long? = null)

@Service
class LedgerMatcher(private val impressions: ImpressionLogRepository, private val conversions: ConversionLogRepository,
                    private val refunds: RefundRepository, private val receipts: EventReceiptRepository,
                    private val plans: AnalysisPlanRepository) {
    /** Compare stored business fields rather than JSON hashes (e.g. equivalent UTC time formats). */
    fun compare(experiment: ExperimentEntity, rows: List<LedgerEntry>,
                relatedOrders: List<LedgerEntry> = emptyList()): List<LedgerCheck> {
        if (rows.isEmpty()) return emptyList()
        val plan = plans.findById(requireNotNull(experiment.id)).orElse(null)?.takeIf { it.usesOrders }
        val expectedOrders = (rows + relatedOrders).filter { it.purchaseId == null }.associateBy { it.eventId }
        val eventIds = rows.map { it.eventId }
        val exposures = impressions.findAllByEventIdIn(rows.map { it.exposureId }.distinct()).associateBy { it.eventId }
        val orders = conversions.findAllByEventIdIn(rows.map { it.purchaseId ?: it.eventId }.distinct()).associateBy { it.eventId }
        val reversals = refunds.findAllById(eventIds).associateBy { it.eventId }
        val used = receipts.findAllById((eventIds + rows.map { it.exposureId } + rows.mapNotNull { it.purchaseId }).distinct())
            .associateBy { it.eventId }
        val missingRefunds = rows.filter { it.purchaseId != null && it.eventId !in reversals }
            .groupBy { it.purchaseId }.mapValues { (_, group) -> group.sumOf { it.amountMinor } }

        return rows.map { row ->
            val exposure = exposures[row.exposureId]?.takeIf { it.experimentKey == experiment.key }
            val version = used[row.exposureId]?.configVersion
            fun check(status: LedgerMatch, amount: Long? = null) = LedgerCheck(row, status, exposure, version, amount)
            // Check even when the exposure or purchase is still in transit. Keep the actual
            // amount visible when the transaction is already recorded but violates the plan.
            val violation = when {
                plan == null -> null
                row.currency != plan.revenueCurrency -> LedgerMatch.PLAN_CURRENCY
                row.purchaseId == null && plan.customMetric?.numerator == MetricNumerator.ITEMS &&
                    row.itemCount == null -> LedgerMatch.PLAN_ITEMS
                else -> null
            }
            if (violation != null && row.eventId !in used) return@map check(violation)
            if (exposure == null) return@map check(when {
                row.exposureId in used || row.eventId in used -> LedgerMatch.INVALID_LINK
                else -> LedgerMatch.WAIT_EXPOSURE
            })
            if (version == null || exposure.timestamp.toInstant(ZoneOffset.UTC) > row.occurredAt ||
                experiment.variants.none { it.name == exposure.variant && it.weight > 0 }) {
                return@map check(LedgerMatch.INVALID_LINK)
            }
            val orderId = row.purchaseId ?: row.eventId
            val order = orders[orderId]
            if (order == null) return@map check(when {
                orderId in used || row.eventId in used -> LedgerMatch.CONFLICT
                row.purchaseId != null -> LedgerMatch.WAIT_PURCHASE
                else -> LedgerMatch.MISSING
            })
            val gross = order.amountMinor
            if (order.experimentKey != experiment.key || order.impressionId != exposure.id || order.userId != exposure.userId ||
                order.variant != exposure.variant || order.eventName != experiment.goalEventName ||
                order.currency != row.currency || gross == null) return@map check(LedgerMatch.CONFLICT)
            val purchasedAt = order.timestamp.toInstant(ZoneOffset.UTC)
            val expected = expectedOrders[orderId]
            val orderChanged = expected != null && (gross != expected.amountMinor ||
                !purchasedAt.equals(expected.occurredAt) || order.itemCount != expected.itemCount)
            if (row.purchaseId == null) return@map check(if (orderChanged) LedgerMatch.CONFLICT else violation ?: LedgerMatch.MATCH, gross)
            if (row.occurredAt < purchasedAt) return@map check(LedgerMatch.INVALID_LINK)
            val refund = reversals[row.eventId]
            when {
                refund != null && refund.purchaseId != order.id -> check(LedgerMatch.CONFLICT)
                refund != null -> {
                    val same = refund.amountMinor == row.amountMinor && refund.occurredAt.toInstant(ZoneOffset.UTC).equals(row.occurredAt)
                    check(if (same) violation ?: LedgerMatch.MATCH else LedgerMatch.CONFLICT, refund.amountMinor)
                }
                orderChanged || row.eventId in used -> check(LedgerMatch.CONFLICT)
                missingRefunds.getValue(orderId) > gross - order.refundedMinor -> check(LedgerMatch.OVER_REFUND)
                else -> check(LedgerMatch.MISSING)
            }
        }
    }
}
