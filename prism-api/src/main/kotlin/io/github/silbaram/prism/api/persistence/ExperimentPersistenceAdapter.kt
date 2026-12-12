package io.github.silbaram.prism.api.persistence

import io.github.silbaram.prism.api.traffic.application.port.out.LoadExperimentPort
import io.github.silbaram.prism.api.conversion.application.port.out.LoadConversionVariantsPort
import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.core.model.Variant
import io.github.silbaram.prism.core.targeting.TargetingRule
import io.github.silbaram.prism.api.traffic.application.port.out.AssignmentDefinition
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.layerAllocation
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
class ExperimentPersistenceAdapter(private val experiments: ExperimentRepository) : LoadExperimentPort, LoadConversionVariantsPort {
    @Transactional(readOnly = true)
    override fun loadConversionVariants(experimentKey: String): List<Variant>? =
        experiments.findByKey(experimentKey)?.variants?.map { Variant(it.name, it.weight) }

    @Transactional(readOnly = true)
    override fun loadExperiment(experimentKey: String): AssignmentDefinition? {
        val row = experiments.assignmentRows(experimentKey).firstOrNull() ?: return null
        val entity = row.experiment
        val experiment = Experiment(entity.key, entity.variants.map { Variant(it.name, it.weight) },
            entity.targetingRules.map { TargetingRule(it.expression) }, entity.trafficAllocation,
            entity.startsAt?.toInstant(java.time.ZoneOffset.UTC), entity.endsAt?.toInstant(java.time.ZoneOffset.UTC),
            entity.layerAllocation(), row.policy.toDomain(), entity.stickyBucketing)
        return AssignmentDefinition(experiment, row.planId != null)
    }
}
