package io.github.silbaram.prism.admin.controller.experiment

import io.github.silbaram.prism.admin.exception.AdminValidationException
import io.github.silbaram.prism.admin.service.ExperimentDesignDraftService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class ExperimentDesignDraftController(private val drafts: ExperimentDesignDraftService) {
    @PostMapping("/admin/experiments/design-draft")
    fun preview(@RequestParam(defaultValue = "") idea: String,
                @RequestParam(defaultValue = "") keyword: String): ResponseEntity<Any> = try {
        ResponseEntity.ok(drafts.preview(idea, keyword))
    } catch (error: AdminValidationException) {
        ResponseEntity.badRequest().body(mapOf("message" to error.message))
    }
}
