package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.SessionJourneyQuery
import io.github.silbaram.prism.admin.service.SessionJourneyService
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

@Controller
class SessionJourneyController(private val experiments: ExperimentService, private val sessions: SessionJourneyService) {
    @GetMapping("/admin/experiments/{id}/journeys/sessions")
    fun index(@PathVariable id: Long, @RequestParam(required = false) from: String?,
              @RequestParam(required = false) until: String?, @RequestParam(required = false) variant: String?,
              @RequestParam(required = false) userId: String?, @RequestParam(required = false) source: String?,
              @RequestParam(required = false) exitPath: String?, model: Model): String {
        val end = until?.let(::journeyTime) ?: LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
        val query = SessionJourneyQuery(from?.let(::journeyTime) ?: end.minusDays(7), end,
            variant?.ifEmpty { null }, userId?.ifEmpty { null }, source?.ifEmpty { null }, exitPath?.ifEmpty { null })
        val experiment = experiments.getExperimentById(id)
        model.addAttribute("experiment", experiment)
        model.addAttribute("query", query)
        model.addAttribute("report", sessions.report(experiment.key, query))
        return "journey/sessions"
    }
}
