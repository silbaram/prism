package io.github.silbaram.prism.api.traffic.application.port.out

import io.github.silbaram.prism.core.model.AnalysisWindow
import io.github.silbaram.prism.core.model.Experiment

data class AssignmentDefinition(val experiment: Experiment, val window: AnalysisWindow?)

interface LoadExperimentPort {
    fun loadExperiment(experimentKey: String): AssignmentDefinition?
}
