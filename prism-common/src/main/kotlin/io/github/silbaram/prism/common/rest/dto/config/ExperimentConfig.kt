package io.github.silbaram.prism.common.rest.dto.config

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

data class ConfigResponse(
    val version: String,
    val experiments: List<ExperimentConfig>,
    val holdout: HoldoutConfig,
    @param:JsonProperty(required = true) val revision: Long,
    val liveFeatures: Map<String, Map<String, Any>>
)

data class HoldoutConfig(val key: String, @param:JsonProperty(required = true) val basisPoints: Int,
                         @param:JsonProperty(required = true) val configured: Boolean)
data class LayerConfig(val key: String, @param:JsonProperty(required = true) val start: Int,
                       @param:JsonProperty(required = true) val end: Int)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class ExperimentConfig(
    val key: String,
    val status: String,
    val variants: List<VariantConfig>,
    val targetingRules: List<String>,
    val goalEventName: String,
    @param:JsonProperty(required = true) val trafficAllocation: Int,
    @param:JsonProperty(required = true) val startsAt: String?,
    @param:JsonProperty(required = true) val endsAt: String?,
    @param:JsonProperty(required = true) val layer: LayerConfig?,
    @param:JsonProperty(required = true) val stickyBucketing: Boolean,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val featureKey: String? = null
)

data class VariantConfig @JvmOverloads constructor(val name: String, @param:JsonProperty(required = true) val weight: Int,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val settings: Map<String, Any>? = null)
