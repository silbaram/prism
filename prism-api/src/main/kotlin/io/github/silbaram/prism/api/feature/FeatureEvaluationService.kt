package io.github.silbaram.prism.api.feature

import com.github.benmanes.caffeine.cache.Caffeine
import io.github.silbaram.prism.api.config.ConfigService
import io.github.silbaram.prism.api.traffic.application.service.StickyAssignmentService
import io.github.silbaram.prism.common.rest.dto.config.ConfigResponse
import io.github.silbaram.prism.common.rest.dto.config.featureExperiments
import io.github.silbaram.prism.common.rest.dto.config.toExperiment
import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.HoldoutPolicy
import io.github.silbaram.prism.core.splitter.TrafficSplitter
import io.github.silbaram.prism.core.targeting.JsonTargetingEvaluator
import io.github.silbaram.prism.core.targeting.UserContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

data class FeatureRequest(val userId: String, val featureKey: String, val defaults: Map<String, Any>,
                          val attributes: Map<String, Any>? = null)

enum class FeatureSource { EXPERIMENT, LIVE, DEFAULT }
enum class FeatureReason { ASSIGNED, NO_ACTIVE_EXPERIMENT, NOT_ELIGIBLE, SETTINGS_MISMATCH }

data class FeatureDecision(val userId: String, val experimentKey: String, val variant: String,
                           val configVersion: String, val exposureEventId: String)

data class FeatureResponse(val values: Map<String, Any>, val source: FeatureSource, val decision: FeatureDecision?,
                           val reason: FeatureReason)

@Service
class FeatureEvaluationService(private val configs: ConfigService, private val sticky: StickyAssignmentService) {
    private data class Definition(val experiment: Experiment, val settings: Map<String, Map<String, Any>?>)
    private val definitions = Caffeine.newBuilder().maximumSize(1).build<String, Map<String, Definition>>()
    private val logger = LoggerFactory.getLogger(javaClass)

    private fun index(snapshot: ConfigResponse): Map<String, Definition> {
        val holdout = HoldoutPolicy(snapshot.holdout.key, snapshot.holdout.basisPoints)
        return buildMap {
            for ((key, config) in snapshot.featureExperiments()) {
                try {
                    config.targetingRules.forEach(JsonTargetingEvaluator::validateSyntax)
                    put(key, Definition(config.toExperiment(holdout), config.variants.associate { it.name to it.settings }))
                } catch (error: IllegalArgumentException) {
                    logger.warn("Excluding invalid feature experiment {}: {}", config.key, error.message)
                }
            }
        }
    }

    fun evaluate(request: FeatureRequest): FeatureResponse {
        val snapshot = configs.snapshot()
        fun baseline(reason: FeatureReason): FeatureResponse {
            val live = snapshot.liveFeatures[request.featureKey]
            if (live != null && FeatureSettings.compatible(live, request.defaults))
                return FeatureResponse(live, FeatureSource.LIVE, null, reason)
            return FeatureResponse(request.defaults, FeatureSource.DEFAULT, null,
                if (live != null) FeatureReason.SETTINGS_MISMATCH else reason)
        }

        val definition = definitions.get(snapshot.version) { index(snapshot) }[request.featureKey] ?: return baseline(FeatureReason.NO_ACTIVE_EXPERIMENT)
        val experiment = definition.experiment
        val proposed = TrafficSplitter.assign(experiment, request.userId, UserContext(request.attributes.orEmpty())) ?: return baseline(FeatureReason.NOT_ELIGIBLE)
        val variant = if (experiment.stickyBucketing) sticky.choose(experiment.key, request.userId, proposed.name) else proposed.name
        val values = definition.settings[variant] ?: return baseline(FeatureReason.SETTINGS_MISMATCH)
        if (!FeatureSettings.compatible(values, request.defaults)) return baseline(FeatureReason.SETTINGS_MISMATCH)
        val decision = FeatureDecision(request.userId, experiment.key, variant, snapshot.version, UUID.randomUUID().toString())
        return FeatureResponse(values, FeatureSource.EXPERIMENT, decision, FeatureReason.ASSIGNED)
    }
}
