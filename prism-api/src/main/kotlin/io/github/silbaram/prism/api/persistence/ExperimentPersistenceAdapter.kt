package io.github.silbaram.prism.api.persistence

import io.github.silbaram.prism.api.conversion.application.port.out.LoadConversionVariantsPort
import io.github.silbaram.prism.api.traffic.application.port.out.AssignmentDefinition
import io.github.silbaram.prism.api.traffic.application.port.out.LoadExperimentPort
import io.github.silbaram.prism.core.model.AnalysisWindow
import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.core.model.HoldoutPolicy
import io.github.silbaram.prism.core.model.Variant
import io.github.silbaram.prism.core.targeting.TargetingRule
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.layerAllocation
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import java.sql.ResultSet
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

internal const val WINDOW_COLUMNS = "a.experiment_id AS plan_id, a.outcome_hours, a.lateness_hours, a.created_at AS plan_created"

internal fun ResultSet.analysisWindow(): AnalysisWindow? {
    val id = getLong("plan_id")
    if (wasNull()) return null
    return AnalysisWindow(id, getInt("outcome_hours"), getInt("lateness_hours"),
        LocalDateTime.ofInstant(getTimestamp("plan_created").toInstant(), ZoneOffset.UTC))
}

@Component
class ExperimentPersistenceAdapter(
    private val experiments: ExperimentRepository, private val jdbc: JdbcTemplate
) : LoadExperimentPort, LoadConversionVariantsPort {
    @Transactional(readOnly = true)
    override fun loadConversionVariants(experimentKey: String): List<Variant>? =
        experiments.findByKey(experimentKey)?.variants?.map { Variant(it.name, it.weight) }

    // One statement supplies a consistent view even if Admin changes the experiment concurrently.
    override fun loadExperiment(experimentKey: String): AssignmentDefinition? =
        jdbc.query(ASSIGNMENT, readAssignment, experimentKey)

    private val readAssignment = ResultSetExtractor<AssignmentDefinition?> { rs ->
        if (!rs.next()) return@ResultSetExtractor null
        val key = rs.getString("experiment_key")
        val window = rs.analysisWindow()
        val holdout = HoldoutPolicy(rs.getString("holdout_key"), rs.getInt("holdout_basis_points"))
        val start = rs.getTimestamp("starts_at")?.toInstant()
        val end = rs.getTimestamp("ends_at")?.toInstant()
        val allocation = rs.getInt("traffic_allocation")
        val sticky = rs.getBoolean("sticky_bucketing")
        val layerKey = rs.getString("layer_key")
        val lower = rs.getObject("layer_start", Int::class.javaObjectType)
        val upper = rs.getObject("layer_end", Int::class.javaObjectType)
        val layer = layerAllocation(layerKey, lower, upper)
        val variants = mutableListOf<Variant>()
        val rules = mutableListOf<TargetingRule>()
        var previousId: Long? = null
        do {
            val id = rs.getLong("variant_id")
            if (id != previousId) variants.add(Variant(rs.getString("name"), rs.getInt("weight")))
            previousId = id
            rs.getString("rule_expression")?.let { rules.add(TargetingRule(it)) }
        } while (rs.next())
        AssignmentDefinition(Experiment(key, variants, rules, allocation, start, end, layer, holdout, sticky), window)
    }

    private companion object {
        // Attach rules only to the first variant so result size grows additively.
        const val ASSIGNMENT = """
            SELECT e.id, e.experiment_key, e.starts_at, e.ends_at, e.traffic_allocation, e.sticky_bucketing,
                   e.layer_key, e.layer_start, e.layer_end, v.name, v.weight, p.holdout_key, p.holdout_basis_points,
                   v.id AS variant_id, r.rule_expression, $WINDOW_COLUMNS
            FROM experiments e JOIN variants v ON v.experiment_id = e.id
            JOIN population_policy p ON p.id = 1
            LEFT JOIN analysis_plans a ON a.experiment_id = e.id
            LEFT JOIN targeting_rules r ON r.experiment_id = e.id
                AND v.id = (SELECT MIN(first_v.id) FROM variants first_v WHERE first_v.experiment_id = e.id)
            WHERE e.experiment_key = ? AND e.status = 'ACTIVE' AND e.feature_key IS NULL
            ORDER BY v.id, r.id
        """
    }
}
