package io.github.silbaram.prism.api.persistence

import io.github.silbaram.prism.api.traffic.application.port.out.LoadExperimentPort
import io.github.silbaram.prism.api.conversion.application.port.out.LoadConversionVariantsPort
import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.core.model.Variant
import io.github.silbaram.prism.core.targeting.TargetingRule
import io.github.silbaram.prism.api.traffic.application.port.out.AssignmentDefinition
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.core.model.HoldoutPolicy
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.layerAllocation
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
class ExperimentPersistenceAdapter(
    private val experiments: ExperimentRepository, private val jdbc: JdbcTemplate
) : LoadExperimentPort, LoadConversionVariantsPort {
    @Transactional(readOnly = true)
    override fun loadConversionVariants(experimentKey: String): List<Variant>? =
        experiments.findByKey(experimentKey)?.variants?.map { Variant(it.name, it.weight) }

    @Transactional(readOnly = true)
    override fun loadExperiment(experimentKey: String): AssignmentDefinition? {
        // A single ordered read on the common path. Rules use a separate read in the same snapshot
        // only when configured, avoiding a variants-by-rules result set.
        val row = jdbc.query(ASSIGNMENT, readAssignment, experimentKey) ?: return null
        val experiment = if (row.ruleOwner == null) row.experiment else row.experiment.copy(
            targetingRules = jdbc.query(
                "SELECT rule_expression FROM targeting_rules WHERE experiment_id = ? ORDER BY id",
                { rs, _ -> TargetingRule(rs.getString(1)) }, row.ruleOwner
            )
        )
        return AssignmentDefinition(experiment, row.planned)
    }

    private data class AssignmentRow(val experiment: Experiment, val ruleOwner: Long?, val planned: Boolean)

    private val readAssignment = ResultSetExtractor<AssignmentRow?> { rs ->
        if (!rs.next()) return@ResultSetExtractor null
        val key = rs.getString("experiment_key")
        val rules = if (rs.getBoolean("has_rules")) rs.getLong("id") else null
        val planned = rs.getObject("plan_id") != null
        val holdout = HoldoutPolicy(rs.getString("holdout_key"), rs.getInt("holdout_basis_points"))
        val start = rs.getTimestamp("starts_at")?.toInstant()
        val end = rs.getTimestamp("ends_at")?.toInstant()
        val allocation = rs.getInt("traffic_allocation")
        val sticky = rs.getBoolean("sticky_bucketing")
        val layerKey = rs.getString("layer_key")
        val lower = rs.getObject("layer_start", Int::class.javaObjectType)
        val upper = rs.getObject("layer_end", Int::class.javaObjectType)
        val layer = layerAllocation(layerKey, lower, upper)
        val variants = buildList {
            do {
                add(Variant(rs.getString("name"), rs.getInt("weight")))
            } while (rs.next())
        }
        AssignmentRow(Experiment(key, variants, trafficAllocation = allocation, startsAt = start, endsAt = end,
            layer = layer, holdout = holdout, stickyBucketing = sticky), rules, planned)
    }

    private companion object {
        const val ASSIGNMENT = """
            SELECT e.id, e.experiment_key, e.starts_at, e.ends_at, e.traffic_allocation, e.sticky_bucketing,
                   e.layer_key, e.layer_start, e.layer_end, v.name, v.weight, p.holdout_key, p.holdout_basis_points,
                   a.experiment_id AS plan_id,
                   EXISTS (SELECT 1 FROM targeting_rules r WHERE r.experiment_id = e.id) AS has_rules
            FROM experiments e JOIN variants v ON v.experiment_id = e.id
            JOIN population_policy p ON p.id = 1
            LEFT JOIN analysis_plans a ON a.experiment_id = e.id
            WHERE e.experiment_key = ? AND e.status = 'ACTIVE' AND e.feature_key IS NULL
            ORDER BY v.id
        """
    }
}
