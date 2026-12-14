package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity

internal object FrontendAi {
    private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

    private val unsafe = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}<>`]|://|www\.""", RegexOption.IGNORE_CASE)

    fun plainText(node: JsonNode, limit: Int): String? = node.textValue()?.takeIf {
        it.isNotBlank() && it.length <= limit && !unsafe.containsMatchIn(it)
    }?.trim()

    fun parse(text: String): JsonNode? = try { mapper.readTree(text) } catch (_: JsonProcessingException) { null }

    fun serialize(payload: Map<String, Any>): String = mapper.writeValueAsString(payload)

    // The local editor remains available independently of these provider request limits.
    fun supports(experiment: ExperimentEntity): Boolean =
        experiment.variants.size in 2..12 && experiment.variants.sumOf { it.settingsJson.orEmpty().length } <= 16_384

    fun settings(experiment: ExperimentEntity): List<Map<String, Any>>? {
        if (!supports(experiment)) return null
        return experiment.variants.map { variant ->
            if (experiment.featureKey == null) emptyMap()
            else FeatureSettings.readValues(variant.settingsJson ?: return null)
        }
    }
}
