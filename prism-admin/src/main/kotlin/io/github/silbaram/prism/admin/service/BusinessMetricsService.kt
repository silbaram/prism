package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisPlanRepository
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Instant
import java.util.Currency

data class RetentionRow(val variant: String, val day: Int, val eligible: Long, val returned: Long) {
    val percent get() = if (eligible == 0L) null else returned * 100.0 / eligible
}

data class RevenueRow(
    val variant: String, val currency: String, val users: Long, val pending: Long, val orders: Long,
    val gross: BigDecimal, val refunds: BigDecimal, val variance: Double?, val interval: AnalysisInterval? = null,
    val difference: Double? = null, val liftPercent: Double? = null
) {
    val net get() = gross - refunds
    val arpu get() = net.divide(users.toBigDecimal(), maxOf(2, net.scale()), RoundingMode.HALF_UP)
    val aov get() = if (orders == 0L) null else net.divide(orders.toBigDecimal(), maxOf(2, net.scale()), RoundingMode.HALF_UP)
    val mean get() = net.toDouble() / users
}

data class BusinessReport(val activity: String, val control: String, val revenue: List<RevenueRow>,
                          val retention: List<RetentionRow>, val caution: String?)

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class BusinessMetricsService(private val experiments: ExperimentService, private val plans: AnalysisPlanRepository,
                             private val analytics: AnalyticsService, private val em: EntityManager) {
    fun report(id: Long, activity: String?, now: Instant = Instant.now()): BusinessReport {
        val experiment = experiments.getExperimentById(id)
        val action = activity ?: experiment.goalEventName
        requireValidInput(action.isNotBlank() && action.length <= 255) { "재방문 이벤트 이름을 확인하세요." }
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val control = plans.findById(id).orElse(null)?.controlVariant ?: variants.firstOrNull().orEmpty()
        val stats = analytics.getExperimentStats(experiment.key)
        val end = Timestamp.from(now)
        fun query(sql: String, bindActivity: Boolean = false): List<Array<*>> {
            val q = em.createNativeQuery(sql).setParameter("experiment", experiment.key).setParameter("asOf", end)
            if (bindActivity) q.setParameter("activity", action)
            return q.resultList.map { it as Array<*> }
        }
        val retention = query(retentionSql, true).flatMap { row ->
            days.mapIndexed { index, day ->
                RetentionRow(row[0] as String, day, row.long(1 + 2 * index), row.long(2 + 2 * index))
            }
        }
        val raw = query(revenueSql).map { row ->
            val currency = row[1] as String
            val scale = Currency.getInstance(currency).defaultFractionDigits
            fun money(index: Int) = row[index].toString().toBigDecimal().movePointLeft(scale)
            RevenueRow(row[0] as String, currency, row.long(2), row.long(3), row.long(4), money(5), money(6),
                (row[7] as? Number)?.toDouble()?.div(BigDecimal.TEN.pow(2 * scale).toDouble()))
        }
        val caution = when {
            stats.srm.status != SrmStatus.PASS -> stats.srm.message
            experiment.status != ExperimentStatus.ENDED -> "종료한 실험에서만 순매출 차이의 신뢰구간을 계산합니다."
            raw.any { it.pending > 0 } -> "첫 노출 후 7일이 지나지 않은 사용자가 있어 매출은 잠정치입니다."
            raw.any { row -> row.users != stats.stats.find { it.variant == row.variant }?.impressions } ->
                "노출 인원과 집계 인원이 다릅니다."
            else -> null
        }
        val controls = raw.filter { it.variant == control }.associateBy { it.currency }
        val comparisons = (variants.size - 1) * controls.size
        val revenue = raw.map { row ->
            val baseline = controls[row.currency]
            if (baseline == null || row.variant !in variants || row.variant == control) row
            else row.copy(
                difference = row.mean - baseline.mean,
                liftPercent = if (baseline.mean > 0) (row.mean / baseline.mean - 1) * 100 else null,
                interval = if (caution != null) null else welchDifference(baseline.users, baseline.mean,
                    baseline.variance, row.users, row.mean, row.variance, comparisons)
            )
        }
        return BusinessReport(action, control, revenue, retention, caution)
    }

    private fun Array<*>.long(index: Int) = (this[index] as Number).toLong()

    // The cohort includes non-buyers. A repeated exposure never resets any clock.
    private val cohort = """
        SELECT user_id, variant, MIN(timestamp) AS first_seen
        FROM log_impression WHERE experiment_key = :experiment AND timestamp <= :asOf
        GROUP BY user_id, variant
    """
    private val days = listOf(1, 7, 30)
    private val retentionSql = """
        SELECT a.variant, ${days.joinToString(", ") { day ->
            val until = "TIMESTAMPADD(DAY, ${day + 1}, a.first_seen)"
            """COUNT(DISTINCT CASE WHEN $until <= :asOf THEN a.user_id END),
               COUNT(DISTINCT CASE WHEN $until <= :asOf AND c.timestamp >= TIMESTAMPADD(DAY, $day, a.first_seen)
                    AND c.timestamp < $until THEN a.user_id END)"""
        }}
        FROM ($cohort) a
        LEFT JOIN log_conversion c ON c.experiment_key = :experiment AND c.user_id = a.user_id
            AND c.variant = a.variant AND c.event_name = :activity
            AND c.timestamp >= TIMESTAMPADD(DAY, 1, a.first_seen) AND c.timestamp < TIMESTAMPADD(DAY, 31, a.first_seen)
            AND EXISTS (SELECT 1 FROM log_impression i WHERE i.id = c.impression_id AND i.timestamp <= c.timestamp)
        GROUP BY a.variant ORDER BY a.variant
    """
    private val revenueSql = """
        SELECT variant, currency, COUNT(*), SUM(pending), SUM(paid), SUM(gross), SUM(refunds),
               VAR_SAMP(gross - refunds)
        FROM (
            SELECT a.variant, a.user_id, m.currency,
                   CASE WHEN TIMESTAMPADD(DAY, 7, a.first_seen) > :asOf THEN 1 ELSE 0 END AS pending,
                   SUM(CASE WHEN c.amount_minor > c.refunded_minor THEN 1 ELSE 0 END) AS paid,
                   COALESCE(SUM(c.amount_minor), 0) AS gross, COALESCE(SUM(c.refunded_minor), 0) AS refunds
            FROM ($cohort) a
            CROSS JOIN (SELECT DISTINCT currency FROM log_conversion WHERE experiment_key = :experiment
                        AND currency IS NOT NULL AND timestamp <= :asOf) m
            LEFT JOIN log_conversion c ON c.experiment_key = :experiment AND c.user_id = a.user_id
                AND c.variant = a.variant AND c.currency = m.currency AND c.timestamp >= a.first_seen
                AND c.timestamp < TIMESTAMPADD(DAY, 7, a.first_seen) AND c.timestamp <= :asOf
            GROUP BY a.variant, a.user_id, a.first_seen, m.currency
        ) per_user GROUP BY variant, currency ORDER BY currency, variant
    """
}
