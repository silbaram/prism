package io.github.silbaram.prism.infrastructure.analysis

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.ZoneOffset

data class WindowTotals(
    val id: String,
    val metric: PrimaryMetric,
    val orders: Long,
    val priced: Long,
    val gross: BigDecimal,
    val refunded: BigDecimal,
    val validOrders: Long,
    val quantified: Long,
    val items: BigDecimal,
    val numerator: MetricNumerator?,
    val denominator: MetricDenominator?,
    val version: Int
)

data class FinalizedOutcome(val id: String, val value: Long?, val invalidReason: String? = null, val denominator: Long? = null)

/** Only the observation rows are locked. The first consistent read must follow that locking read. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class ObservationFinalizationStore(private val jdbc: NamedParameterJdbcTemplate) {
    fun lockDue(ids: List<String>, now: LocalDateTime): List<String> =
        jdbc.queryForList("""
            SELECT id FROM analysis_observations
            WHERE id IN (:ids) AND finalized_at IS NULL AND matures_at <= :now
              AND (finalization_retry_at IS NULL OR finalization_retry_at <= :now)
            ORDER BY id FOR UPDATE
        """, mapOf("ids" to ids, "now" to Timestamp.from(now.toInstant(ZoneOffset.UTC))), String::class.java)

    fun totals(ids: List<String>): List<WindowTotals> =
        jdbc.query(TOTALS, mapOf("ids" to ids)) { rs, _ ->
            WindowTotals(rs.getString("id"), PrimaryMetric.valueOf(rs.getString("primary_metric")),
                rs.getLong("orders"), rs.getLong("priced"), rs.getBigDecimal("gross") ?: BigDecimal.ZERO,
                rs.getBigDecimal("refunded") ?: BigDecimal.ZERO, rs.getLong("valid_orders"),
                rs.getLong("quantified"), rs.getBigDecimal("items") ?: BigDecimal.ZERO,
                rs.getString("metric_numerator")?.let(MetricNumerator::valueOf),
                rs.getString("metric_denominator")?.let(MetricDenominator::valueOf), rs.getInt("metric_version"))
        }.also { check(it.size == ids.size) { "Missing experiment or analysis plan" } }

    // Bind one group for each distinct result. Even a batch of different purchase amounts uses one UPDATE.
    fun complete(rows: List<FinalizedOutcome>, now: LocalDateTime) {
        val args = mutableMapOf<String, Any?>(
            "ids" to rows.map { it.id }, "now" to Timestamp.from(now.toInstant(ZoneOffset.UTC))
        )
        fun cases(groups: Map<*, List<FinalizedOutcome>>, default: String, bind: (String) -> String): String {
            if (groups.isEmpty()) return default
            val clauses = groups.map { (value, members) ->
                val key = "v${args.size}"
                args["${key}Ids"] = members.map { it.id }
                args[key] = value
                "WHEN id IN (:${key}Ids) THEN ${bind(":$key")}"
            }
            return "CASE ${clauses.joinToString(" ")} ELSE $default END"
        }
        // Cast before CASE promotion so large amounts never pass through a floating point result.
        val amounts = rows.groupBy { it.value }.filterKeys { it != 0L }
        val reasons = rows.groupBy { it.invalidReason }.filterKeys { it != null }
        val amount = cases(amounts, "0") { "CAST($it AS DECIMAL(20,0))" }
        val denominator = cases(rows.groupBy { it.denominator }.filterKeys { it != null }, "NULL") {
            "CAST($it AS DECIMAL(20,0))"
        }
        val reason = cases(reasons, "invalid_reason") { it }
        val changed = jdbc.update("""
            UPDATE analysis_observations SET outcome_value = $amount, outcome_denominator = $denominator, invalid_reason = $reason,
                finalized_at = :now, finalization_retry_at = NULL, finalization_attempts = 0
            WHERE id IN (:ids) AND finalized_at IS NULL
        """, args)
        check(changed == rows.size)
    }

    private companion object {
        val retentionHours = PrimaryMetric.entries.mapNotNull { metric ->
            metric.retentionDay?.let { "WHEN '${metric.name}' THEN ${it * 24}" }
        }.joinToString(" ")

        // Each purchase must point to an exposure for the same experiment, user and variant.
        // Sum refunds per purchase so two refunds never count the original sale twice.
        val TOTALS = """
            SELECT id, primary_metric, metric_numerator, metric_denominator, metric_version,
                   COUNT(order_id) AS orders, SUM(amount_minor) AS gross, SUM(refund) AS refunded,
                   COUNT(CASE WHEN currency = revenue_currency THEN amount_minor END) AS priced,
                   COUNT(CASE WHEN amount_minor > refund THEN 1 END) AS valid_orders,
                   COUNT(CASE WHEN amount_minor > refund THEN item_count END) AS quantified,
                   SUM(CASE WHEN amount_minor > refund THEN item_count END) AS items
              FROM (
                SELECT o.id, p.primary_metric, p.metric_numerator, p.metric_denominator, p.metric_version,
                       p.revenue_currency, c.id AS order_id, c.currency, c.amount_minor, c.item_count,
                       CASE WHEN c.refunded_minor > 0
                            AND (p.primary_metric = 'NET_REVENUE_PER_USER'
                                 OR (p.primary_metric = 'CUSTOM' AND p.metric_numerator <> 'EVENTS'))
                         THEN COALESCE((SELECT SUM(r.amount_minor) FROM revenue_refund r
                              WHERE r.purchase_id = c.id AND r.occurred_at < o.matures_at), 0)
                         ELSE 0 END AS refund
                  FROM analysis_observations o
                  JOIN analysis_plans p ON p.experiment_id = o.experiment_id
                  JOIN experiments e ON e.id = o.experiment_id
                  LEFT JOIN log_conversion c ON c.experiment_key = e.experiment_key AND c.event_name = e.goal_event_name
                   AND c.user_id = o.user_id AND c.variant = o.variant
                   AND c.timestamp >= TIMESTAMPADD(HOUR, CASE p.primary_metric $retentionHours ELSE 0 END, o.exposed_at)
                   AND c.timestamp < o.outcome_ends_at
                   AND EXISTS (SELECT 1 FROM log_impression i WHERE i.id = c.impression_id
                       AND i.experiment_key = c.experiment_key AND i.user_id = c.user_id AND i.variant = c.variant)
                 WHERE o.id IN (:ids)
              ) purchases
             GROUP BY id, primary_metric, metric_numerator, metric_denominator, metric_version
        """
    }
}
