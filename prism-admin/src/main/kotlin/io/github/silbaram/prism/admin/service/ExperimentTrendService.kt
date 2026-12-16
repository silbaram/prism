package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

data class TrendPoint(
    val day: LocalDate,
    val exposed: Long,
    val cohortConverted: Long,
    val cumulativeExposed: Long,
    val cumulativeConverted: Long
)

data class VariantTrend(val variant: String, val points: List<TrendPoint>)

@Service
class ExperimentTrendService(
    private val experiments: ExperimentRepository,
    private val jdbc: NamedParameterJdbcTemplate
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun trends(id: Long): List<VariantTrend> {
        val experiment = experiments.findById(id).orElseThrow { ExperimentNotFoundException(id) }
        val series = linkedMapOf<String, MutableList<TrendPoint>>()
        val parameters = mapOf("experiment" to experiment.key, "goal" to experiment.goalEventName)
        jdbc.query(DAILY_COUNTS, parameters) { row ->
            val points = series.getOrPut(row.getString("variant")) { mutableListOf() }
            val previous = points.lastOrNull()
            val exposed = row.getLong("exposed")
            points += TrendPoint(
                row.getObject("activity_day", LocalDate::class.java),
                exposed,
                row.getLong("cohort_converted"),
                (previous?.cumulativeExposed ?: 0) + exposed,
                (previous?.cumulativeConverted ?: 0) + row.getLong("new_converted")
            )
        }
        return series.map { (variant, points) -> VariantTrend(variant, points) }
    }

    // Emit a cohort observation and (when present) a separate first conversion per user.
    // Match AnalyticsService attribution even for skewed clocks, without plotting a
    // conversion before the user's first exposure. Only non-empty days leave the database.
    private companion object {
        const val DAILY_COUNTS = """
            SELECT variant, activity_day, SUM(is_exposure) AS exposed,
                   SUM(cohort_goal) AS cohort_converted, SUM(1 - is_exposure) AS new_converted
            FROM (
                SELECT f.variant,
                       CASE WHEN k.is_exposure = 1 THEN f.first_seen ELSE f.first_goal END AS activity_day,
                       k.is_exposure,
                       CASE WHEN f.first_goal IS NULL THEN 0 ELSE k.is_exposure END AS cohort_goal
                FROM (
                    SELECT i.variant, CAST(MIN(i.timestamp) AS DATE) AS first_seen,
                           CASE WHEN MIN(c.timestamp) IS NOT NULL
                                THEN CAST(GREATEST(MIN(i.timestamp), MIN(c.timestamp)) AS DATE) END AS first_goal
                    FROM log_impression i
                    LEFT JOIN log_conversion c ON c.impression_id = i.id
                        AND c.experiment_key = i.experiment_key AND c.user_id = i.user_id
                        AND c.variant = i.variant AND c.event_name = :goal
                    WHERE i.experiment_key = :experiment
                    GROUP BY i.user_id, i.variant
                ) f
                CROSS JOIN (SELECT 1 AS is_exposure UNION ALL SELECT 0) k
                WHERE k.is_exposure = 1 OR f.first_goal IS NOT NULL
            ) activity
            GROUP BY variant, activity_day
            ORDER BY activity_day, variant
        """
    }
}
