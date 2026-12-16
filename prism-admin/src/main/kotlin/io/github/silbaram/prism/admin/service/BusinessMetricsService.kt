package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisPlanRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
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
                             private val impressions: ImpressionLogRepository, private val em: EntityManager) {
    fun report(id: Long, activity: String?, now: Instant = Instant.now()): BusinessReport {
        val experiment = experiments.getExperimentById(id)
        val action = activity ?: experiment.goalEventName
        requireValidInput(action.isNotBlank() && action.length <= 255) { "재방문 이벤트 이름을 확인하세요." }
        val variants = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val control = plans.findById(id).orElse(null)?.controlVariant ?: variants.firstOrNull().orEmpty()
        val end = Timestamp.from(now)
        fun query(sql: String, bindActivity: Boolean = false): List<Array<*>> {
            val q = em.createNativeQuery(sql).setParameter("experiment", experiment.key).setParameter("asOf", end)
            if (bindActivity) q.setParameter("activity", action)
            return q.resultList.map { it as Array<*> }
        }
        val cohorts = query(cohortSql)
        val exposed = cohorts.associate { (it[0] as String) to it.long(1) }
        val srm = sampleRatioMismatch(experiment.variants.map { it.name to it.weight }, exposed,
            impressions.countExposedUsers(experiment.key))
        val current = cohorts.filter { it.long(2) > 0 }
        val returns = query(retentionSql, true).associateBy { it[0] as String }
        val retention = current.flatMap { row ->
            val variant = row[0] as String
            days.mapIndexed { index, day ->
                RetentionRow(variant, day, row.long(index + 4), returns[variant]?.long(index + 1) ?: 0L)
            }
        }
        // Expand only the per-variant totals across currencies, including cohorts without orders.
        val raw = query(revenueSql).groupBy { it[1] as String }.flatMap { (currency, rows) ->
            val byVariant = rows.associateBy { it[0] as String }
            val scale = Currency.getInstance(currency).defaultFractionDigits
            current.map { cohort ->
                val variant = cohort[0] as String
                val row = byVariant[variant]
                val users = cohort.long(2)
                fun money(index: Int) = (row?.get(index)?.toString()?.toBigDecimal() ?: BigDecimal.ZERO).movePointLeft(scale)
                val gross = money(4)
                val refunds = money(5)
                val variance = varianceIncludingZeros(users, row?.long(2) ?: 0, (gross - refunds).toDouble(),
                    ((row?.get(6) as? Number)?.toDouble() ?: 0.0) / BigDecimal.TEN.pow(2 * scale).toDouble())
                RevenueRow(variant, currency, users, cohort.long(3), row?.long(3) ?: 0, gross, refunds, variance)
            }
        }
        val caution = when {
            srm.status != SrmStatus.PASS -> srm.message
            experiment.status != ExperimentStatus.ENDED -> "종료한 실험에서만 순매출 차이의 신뢰구간을 계산합니다."
            raw.any { it.pending > 0 } -> "첫 노출 후 7일이 지나지 않은 사용자가 있어 매출은 잠정치입니다."
            cohorts.any { it.long(1) != it.long(2) } ->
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
    private val days = listOf(1, 7, 30)
    private val cohortSql = """
        SELECT variant, COUNT(*), SUM(CASE WHEN first_seen <= :asOf THEN 1 ELSE 0 END),
            SUM(CASE WHEN first_seen <= :asOf AND TIMESTAMPADD(DAY, 7, first_seen) > :asOf THEN 1 ELSE 0 END),
            ${days.joinToString(", ") { "SUM(CASE WHEN TIMESTAMPADD(DAY, ${it + 1}, first_seen) <= :asOf THEN 1 ELSE 0 END)" }}
        FROM (SELECT user_id, variant, MIN(timestamp) AS first_seen
              FROM log_impression WHERE experiment_key = :experiment GROUP BY user_id, variant) a
        GROUP BY variant ORDER BY variant
    """

    // Look up the first exposure only for users who generated a relevant event.
    private val attributed = """
        SELECT c.id, c.user_id, c.variant, c.timestamp, c.currency, c.amount_minor, c.refunded_minor,
            (SELECT MIN(x.timestamp) FROM log_impression x WHERE x.experiment_key = c.experiment_key
                AND x.user_id = c.user_id AND x.variant = c.variant) AS first_seen
        FROM log_conversion c JOIN log_impression i ON i.id = c.impression_id
            AND i.experiment_key = c.experiment_key AND i.user_id = c.user_id AND i.variant = c.variant
            AND i.timestamp <= c.timestamp
        WHERE c.experiment_key = :experiment AND c.timestamp <= :asOf
    """
    private val retentionSql = """
        SELECT variant, ${days.joinToString(", ") { day ->
            val until = "TIMESTAMPADD(DAY, ${day + 1}, first_seen)"
            """COUNT(DISTINCT CASE WHEN $until <= :asOf AND timestamp >= TIMESTAMPADD(DAY, $day, first_seen)
                AND timestamp < $until THEN user_id END)"""
        }}
        FROM ($attributed AND c.event_name = :activity) events GROUP BY variant
    """
    private val revenueSql = """
        SELECT variant, currency, COUNT(*), SUM(paid), SUM(gross), SUM(refunds), VAR_POP(gross - refunds)
        FROM (
            SELECT variant, user_id, currency,
                SUM(CASE WHEN amount_minor > refunded THEN 1 ELSE 0 END) AS paid,
                SUM(amount_minor) AS gross, SUM(refunded) AS refunds
            FROM (
                SELECT variant, user_id, currency, amount_minor,
                    CASE WHEN refunded_minor = 0 THEN 0 ELSE COALESCE((
                        SELECT SUM(r.amount_minor) FROM revenue_refund r
                        WHERE r.purchase_id = orders.id AND r.occurred_at <= :asOf
                    ), 0) END AS refunded
                FROM ($attributed AND c.currency IS NOT NULL) orders
                WHERE timestamp < TIMESTAMPADD(DAY, 7, first_seen)
            ) eligible
            GROUP BY variant, user_id, currency
        ) per_user GROUP BY currency, variant ORDER BY currency, variant
    """
}

// Combine the observed group with a second group of zeroes using the parallel variance formula.
internal fun varianceIncludingZeros(users: Long, observed: Long, sum: Double, populationVariance: Double): Double? {
    require(observed in 0..users)
    if (users < 2) return null
    if (observed == 0L) return 0.0
    val between = (sum / observed) * (sum / users) * (users - observed)
    return (populationVariance * observed + between) / (users - 1)
}
