package io.github.silbaram.prism.common.rest.dto.config

import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.HoldoutPolicy
import io.github.silbaram.prism.core.model.LayerAllocation
import io.github.silbaram.prism.core.model.Variant
import io.github.silbaram.prism.core.targeting.TargetingRule
import java.time.Instant

fun ExperimentConfig.toExperiment(holdout: HoldoutPolicy) = Experiment(
    key, variants.map { Variant(it.name, it.weight) }, targetingRules.map(::TargetingRule),
    trafficAllocation, startsAt?.let(Instant::parse), endsAt?.let(Instant::parse),
    layer?.let { LayerAllocation(it.key, it.start, it.end) }, holdout, stickyBucketing
)

/** Only a uniquely owned feature can identify the experiment to evaluate. */
fun ConfigResponse.featureExperiments(): Map<String, ExperimentConfig> =
    experiments.filter { it.featureKey?.let(FeatureSettings::validKey) == true }
        .groupBy { requireNotNull(it.featureKey) }
        .mapNotNull { (key, candidates) -> candidates.singleOrNull()?.let { key to it } }.toMap()
