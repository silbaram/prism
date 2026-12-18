package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.Optional

@Service
class ResultExplanationModel(private val ai: ExperimentAiClient) {
    val minGroupUsers get() = ai.minGroupUsers
    val status get() = ai.status
    private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    private val cache = Caffeine.newBuilder().maximumSize(128).expireAfterWrite(Duration.ofMinutes(10))
        .build<ExplanationInput, Optional<ExplanationSelection>>()

    internal fun prioritize(input: ExplanationInput): ExplanationSelection? {
        if (!status.ready) return null
        val selection = cache.get(input) { Optional.ofNullable(requestSelection(it)) } ?: return null
        if (selection.isEmpty) cache.asMap().remove(input, selection)
        return selection.orElse(null)
    }

    private fun requestSelection(input: ExplanationInput): ExplanationSelection? {
        try {
            val content = ai.complete(SYSTEM_PROMPT, mapper.writeValueAsString(input), maxOutputTokens = 200) ?: return null
            return parseSelection(content, input)
        } catch (_: com.fasterxml.jackson.core.JsonProcessingException) { /* Unusable structured response. */ }
        return null
    }

    private fun parseSelection(text: String, input: ExplanationInput): ExplanationSelection? {
        val json = mapper.readTree(text)
        if (!json.isObject || json.size() != 2) return null
        val groups = json.path("groups")
        val checks = json.path("checks")
        if (!groups.isArray || groups.size() !in minOf(1, input.groups.size)..minOf(2, input.groups.size) ||
            !checks.isArray || checks.size() !in 1..2) return null
        if (groups.any { !it.isIntegralNumber || !it.canConvertToInt() }) return null
        val groupIds = groups.map { it.intValue() }
        if (groupIds.distinct().size != groupIds.size || groupIds.any { id -> input.groups.none { it.id == id } }) return null
        val checkIds = checks.map { item ->
            if (!item.isTextual) return null
            input.allowedChecks.firstOrNull { it.name == item.textValue() } ?: return null
        }
        if (checkIds.distinct().size != checkIds.size) return null
        return ExplanationSelection(groupIds, checkIds)
    }

    private companion object {
        val SYSTEM_PROMPT = """
            Organize an A/B test explanation using only the supplied aggregate data.
            Return exactly the JSON keys groups and checks. groups must contain up to two distinct supplied group IDs in the order most helpful to inspect, or an empty array if there are no groups.
            checks must contain one or two distinct allowedChecks values, in order of usefulness for the supplied data quality and comparison status.
            Prioritize requiredChecks, especially collection problems and unmet sample targets. Never declare a winner.
            For planned metrics, users counts completed observations. Intervals describe conversion rates for CONVERSION_RATE and differences from control for other metrics.
            Monetary values and their intervals are withheld. Do not infer them.
            Return only those identifiers. The application renders the observations, statistical status, and check descriptions.
        """.trimIndent()
    }
}
