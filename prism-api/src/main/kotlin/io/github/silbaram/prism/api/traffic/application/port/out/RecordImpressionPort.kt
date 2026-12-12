package io.github.silbaram.prism.api.traffic.application.port.out

interface RecordImpressionPort {
    fun recordImpression(definition: AssignmentDefinition, variantName: String, userId: String): Long
}
