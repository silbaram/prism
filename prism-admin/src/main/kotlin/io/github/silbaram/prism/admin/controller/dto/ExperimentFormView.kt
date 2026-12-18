package io.github.silbaram.prism.admin.controller.dto

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus

/** Raw strings preserve rejected numeric/date input without mutating managed JPA entities. */
data class ExperimentFormView(
    val id: Long?, val editVersion: String, val key: String, val description: String, val goalEventName: String,
    val status: ExperimentStatus, val selectedStatus: String, val configurationLocked: Boolean,
    val trafficAllocation: String, val minimumAllocation: Int,
    val startsAt: String, val endsAt: String, val guardrailEvents: String,
    val variants: List<VariantInput>, val targetingRules: List<RuleInput>,
    val layerKey: String, val layerStart: String, val layerEnd: String, val stickyBucketing: Boolean, val featureKey: String,
    val automated: Boolean = false
) {
    val hasAdvancedSettings: Boolean get() = stickyBucketing ||
        listOf(startsAt, endsAt, layerKey, layerStart, layerEnd, guardrailEvents).any(String::isNotEmpty)

    val startsAtInputType: String get() = utcDateTimeInputType(startsAt)
    val endsAtInputType: String get() = utcDateTimeInputType(endsAt)

    data class VariantInput(val name: String, val weight: String, val settingsJson: String = "")
    data class RuleInput(val expression: String)

    companion object {
        fun from(entity: ExperimentEntity?, locked: Boolean, input: Map<String, String>? = null): ExperimentFormView {
            fun value(name: String, fallback: String) = if (input == null) fallback else input[name].orEmpty()
            fun indices(collection: String, limit: Int) = input.orEmpty().keys.mapNotNull {
                Regex("$collection\\[([0-9]+)]\\..+").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull()
            }.filter { it in 0 until limit }.toSortedSet()
            val status = entity?.status ?: ExperimentStatus.DRAFT
            val allocation = entity?.trafficAllocation ?: 100
            val selectedStatus = input?.get("status")?.takeUnless { it == "ENDED" && status != ExperimentStatus.ENDED }
                ?: status.name
            // A stale draft can be rejected after another operator locks the experiment.
            // Always show the persisted feature and variants together in the read-only comparison.
            val featureKey = if (locked) entity?.featureKey.orEmpty() else value("featureKey", entity?.featureKey.orEmpty())
            return ExperimentFormView(entity?.id, value("editVersion", entity?.editVersion?.toString().orEmpty()), value("key", entity?.key.orEmpty()), value("description", entity?.description.orEmpty()),
                value("goalEventName", entity?.goalEventName.orEmpty()), status, selectedStatus, locked,
                if (input == null || entity?.automation != null) allocation.toString() else input["trafficAllocation"] ?: "100",
                if (locked) allocation else 0,
                value("startsAt", entity?.startsAt?.toString().orEmpty()), value("endsAt", entity?.endsAt?.toString().orEmpty()),
                value("guardrailEvents", entity?.guardrailEventNames.orEmpty().sorted().joinToString("\n")),
                if (input != null && !locked) indices("variants", 256).map { VariantInput(value("variants[$it].name", ""), value("variants[$it].weight", ""), value("variants[$it].settingsJson", "")) }
                else if (entity?.id == null) listOf(VariantInput("", "50"), VariantInput("", "50"))
                else entity.variants.map { VariantInput(it.name, it.weight.toString(), it.settingsJson.orEmpty()) },
                if (input != null) indices("targetingRules", 100).map { RuleInput(value("targetingRules[$it].expression", "")) }
                else entity?.targetingRules.orEmpty().map { RuleInput(it.expression) },
                value("layerKey", entity?.layerKey.orEmpty()), value("layerStart", entity?.layerStart?.toString().orEmpty()),
                value("layerEnd", entity?.layerEnd?.toString().orEmpty()),
                if (input == null) entity?.stickyBucketing == true else input["stickyBucketing"] == "true",
                featureKey, entity?.automation != null)
        }
    }
}
