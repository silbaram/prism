package io.github.silbaram.prism.admin.controller.experiment

import io.github.silbaram.prism.admin.service.ExperimentTrendService
import io.github.silbaram.prism.admin.service.VariantTrend
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

@RestController
class ExperimentTrendController(private val trends: ExperimentTrendService) {
    @GetMapping("/admin/experiments/{id}/conversion-trends")
    fun series(@PathVariable id: Long): ResponseEntity<List<VariantTrend>> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(trends.trends(id))
}
