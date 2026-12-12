package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.service.BusinessMetricsService
import io.github.silbaram.prism.admin.service.ExperimentService
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*

@Controller
class BusinessMetricsController(private val metrics: BusinessMetricsService, private val experiments: ExperimentService) {
    @GetMapping("/admin/experiments/{id}/business")
    fun business(@PathVariable id: Long, @RequestParam(required = false) activity: String?, model: Model): String {
        model.addAttribute("experiment", experiments.getExperimentById(id))
        model.addAttribute("report", metrics.report(id, activity))
        return "experiment/business"
    }
}
