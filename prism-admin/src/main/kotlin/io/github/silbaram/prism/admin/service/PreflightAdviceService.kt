package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.stereotype.Service
import java.io.Serializable
import java.time.Instant

data class PreflightAdvice(val checks: List<PreflightCheck>, val source: ExplanationSource, val provider: String? = null)

internal data class SavedPreflightAdvice(
    val experimentId: Long,
    val findings: List<PreflightFinding>,
    val source: ExplanationSource,
    val provider: String?,
    val expiresAt: Instant
) : Serializable {
    fun restore(id: Long, report: ExperimentPreflight): PreflightAdvice? {
        if (experimentId != id || !Instant.now().isBefore(expiresAt)) return null
        val pending = report.pending.associateBy { it.finding }
        if (findings.toSet() != pending.keys) return null
        return PreflightAdvice(findings.map(pending::getValue), source, provider)
    }
}

@Service
class PreflightAdviceService(private val ai: ExperimentAiClient) {
    val configured: Boolean get() = ai.configured && !ai.providerLabel.isNullOrBlank()
    private val json = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

    internal fun recommend(experimentId: Long, report: ExperimentPreflight): SavedPreflightAdvice {
        val advice = prioritize(report)
        return SavedPreflightAdvice(experimentId, advice.checks.map { it.finding }, advice.source, advice.provider,
            Instant.now().plusSeconds(15 * 60))
    }

    fun prioritize(report: ExperimentPreflight): PreflightAdvice {
        val pending = report.pending
        if (pending.size < 2 || !configured) return PreflightAdvice(pending, ExplanationSource.LOCAL)

        val findings = pending.associateBy { it.finding.name }
        val payload = json.writeValueAsString(mapOf("findings" to findings.keys))
        val content = ai.complete(PROMPT, payload, 160)
        val order = content?.let { readOrder(it, findings) }
        return if (order == null) PreflightAdvice(pending, ExplanationSource.MODEL_UNAVAILABLE)
            else PreflightAdvice(order, ExplanationSource.AI_ASSISTED, ai.providerLabel)
    }

    private fun readOrder(content: String, findings: Map<String, PreflightCheck>): List<PreflightCheck>? {
        val result = try { json.readTree(content) ?: return null } catch (_: JsonProcessingException) { return null }
        if (!result.isObject || result.size() != 1) return null
        val order = result.path("priorities")
        if (!order.isArray || order.size() != findings.size) return null
        val prioritized = order.map { item -> findings[item.textValue()] ?: return null }
        return prioritized.takeIf { it.toSet().size == findings.size }
    }

    private companion object {
        val PROMPT = """
            Order the supplied A/B experiment findings by the order an operator should address them before launching.
            Give preference to whether variants differ and the goal can be measured, then to evidence and statistical planning.
            GOAL_QA_CONFIRMED means QA verified the goal and the operator can check production collection after launch.
            Return exactly one JSON object with the key priorities containing all supplied finding codes once each.
        """.trimIndent()
    }
}
