package io.github.silbaram.prism.api.traffic.application.port.out

import io.github.silbaram.prism.core.model.Experiment

data class AssignmentDefinition(val experiment: Experiment, val hasAnalysisPlan: Boolean)

interface LoadExperimentPort {
    fun loadExperiment(experimentKey: String): AssignmentDefinition?
}
