package io.github.silbaram.prism.api.event

import io.github.silbaram.prism.api.pipeline.PipelineMode
import io.github.silbaram.prism.api.pipeline.PipelineProperties
import io.github.silbaram.prism.common.rest.dto.event.*
import io.github.silbaram.prism.infrastructure.ledger.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant

@Component
@EnableScheduling
@ConditionalOnProperty(name = ["prism.ledger.enabled"], matchIfMissing = true)
class LedgerScheduler(private val worker: LedgerWorker) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${prism.ledger.interval-ms:5000}")
    fun tick() {
        try { worker.process() }
        catch (error: RuntimeException) {
            log.warn("Ledger processing interrupted, will retry: {}", error.javaClass.simpleName)
        }
    }
}

@Component
class LedgerWorker(private val entries: LedgerEntryRepository, private val matcher: LedgerMatcher,
                   private val ingestion: EventIngestionService, private val pipeline: PipelineProperties,
                   private val outbox: PipelineOutboxRepository, manager: PlatformTransactionManager) {
    private val tx = TransactionTemplate(manager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }
    private data class Claim(val id: Long, val attempt: Int, val event: ClientEvent)

    fun process(now: Instant = Instant.now()) {
        if (pipeline.mode == PipelineMode.KAFKA && !pipeline.consumerEnabled) return
        // The confirmed rows are already durable. Release DB locks before the materializer starts its own transactions.
        val claims = tx.execute {
            val due = entries.due(now, PageRequest.of(0, 100))
            if (due.isEmpty() || pipeline.mode == PipelineMode.KAFKA && outbox.count() >= pipeline.maxOutboxRows)
                return@execute emptyList()
            due.groupBy { it.batch }.flatMap { (batch, rows) ->
                val experiment = batch.experiment
                val deadline = requireNotNull(batch.requestedAt).plus(Duration.ofDays(7))
                // The original purchase may have been processed in a different claim or arrived via the SDK.
                val references = rows.mapNotNull { it.purchaseId }.toSet() - rows.map { it.eventId }.toSet()
                val originals = if (references.isEmpty()) emptyList()
                    else entries.findAllByBatchIdAndEventIdIn(batch.id!!, references)
                matcher.compare(experiment, rows, originals).mapNotNull { check ->
                    val row = check.row
                    row.attempts++
                    row.retryAt = null
                    when {
                        check.result == LedgerMatch.MATCH -> row.state = LedgerState.DONE
                        check.result.blocked -> row.state = LedgerState.REJECTED
                        now >= deadline -> row.state = LedgerState.EXPIRED
                        check.result == LedgerMatch.MISSING -> {
                            val exposure = requireNotNull(check.exposure)
                            val money = Revenue(row.amountMinor, row.currency, row.purchaseId, row.itemCount)
                            row.retryAt = now.plusSeconds(120)
                            return@mapNotNull Claim(row.id!!, row.attempts, ClientEvent(row.eventId, "conversion",
                                exposure.userId, experiment.key, exposure.variant, row.occurredAt.toString(),
                                requireNotNull(check.configVersion), experiment.goalEventName, row.exposureId,
                                extensions = mapOf(Revenue.FIELD to money.metadata())))
                        }
                        else -> row.retryAt = minOf(deadline, retry(now, row.attempts))
                    }
                    null
                }
            }
        }.orEmpty()
        if (claims.isEmpty()) return

        // Different files can reference the same ID. Never merge results of conflicting payloads by event ID.
        val outcomes = claims.associateBy({ it.id }, { ingestion.ingest(listOf(it.event)).results.single().status })
        val leases = claims.associateBy { it.id }
        tx.executeWithoutResult {
            for (row in entries.lock(outcomes.keys)) {
                if (row.state != LedgerState.PENDING || row.attempts != leases.getValue(row.id!!).attempt) continue
                row.retryAt = null
                when (outcomes.getValue(row.id!!)) {
                    EventStatus.ACCEPTED, EventStatus.DUPLICATE -> row.state = LedgerState.DONE
                    EventStatus.REJECTED -> row.state = LedgerState.REJECTED
                    EventStatus.RETRY -> row.retryAt = retry(now, row.attempts)
                    EventStatus.QUEUED -> error("Materialization cannot enqueue recursively")
                }
            }
        }
    }

    private fun retry(now: Instant, attempts: Int) = now.plusSeconds(minOf(3600L, 5L shl minOf(10, attempts - 1)))
}
