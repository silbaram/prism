package io.github.silbaram.prism.api.pipeline

import io.github.silbaram.prism.common.rest.dto.diagnostics.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.PipelineInboxRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.PipelineOutboxRepository
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.*

@Service
class PipelineDiagnosticsService(
    private val properties: PipelineProperties,
    private val inbox: PipelineInboxRepository,
    private val outbox: PipelineOutboxRepository
) {
    @Transactional(readOnly = true)
    fun snapshot(): PipelineDiagnostics {
        val now = Instant.now()
        fun age(value: LocalDateTime?) = value?.let { Duration.between(it.toInstant(ZoneOffset.UTC), now).seconds.coerceAtLeast(0) }
        val intake = inbox.diagnostics(LocalDateTime.ofInstant(now, ZoneOffset.UTC))
        val exports = outbox.diagnostics()
        return PipelineDiagnostics(now, properties.mode.name,
            properties.mode == PipelineMode.KAFKA && properties.consumerEnabled,
            InboxDiagnostics(intake.pending, intake.due, intake.attempted, intake.completed, intake.rejected, age(intake.oldest)),
            OutboxDiagnostics(exports.pending, exports.warehouse, exports.deadLetter, age(exports.oldest)))
    }
}

@RestController
class PipelineDiagnosticsController(private val diagnostics: PipelineDiagnosticsService) {
    @GetMapping("/api/internal/pipeline/diagnostics")
    fun snapshot(): ResponseEntity<PipelineDiagnostics> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(diagnostics.snapshot())
}
