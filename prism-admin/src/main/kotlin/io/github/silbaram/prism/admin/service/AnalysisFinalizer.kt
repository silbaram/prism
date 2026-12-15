package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.analysis.FinalizedOutcome
import io.github.silbaram.prism.infrastructure.analysis.ObservationFinalizationStore
import io.github.silbaram.prism.infrastructure.analysis.WindowTotals
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.InvalidDataAccessResourceUsageException
import org.springframework.dao.TransientDataAccessException
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.time.*

@Service
class AnalysisFinalizer(private val observations: AnalysisObservationRepository,
                        private val store: ObservationFinalizationStore,
                        manager: PlatformTransactionManager,
                        @param:Value("\${prism.analysis.finalization-enabled:true}") private val enabled: Boolean) {
    private val transaction = TransactionTemplate(manager)
    private val logger = org.slf4j.LoggerFactory.getLogger(javaClass)
    @Scheduled(fixedDelayString = "\${prism.analysis.finalization-interval-ms:5000}")
    fun tick() {
        if (!enabled) return
        val cutoff = LocalDateTime.now(ZoneOffset.UTC)
        val started = System.nanoTime()
        repeat(10) {
            if (Thread.currentThread().isInterrupted || finalizeDue(cutoff) < PAGE_SIZE) return
            if (System.nanoTime() - started >= Duration.ofSeconds(2).toNanos()) return
        }
    }

    fun finalizeDue(now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)): Int =
        observations.due(now, PageRequest.of(0, PAGE_SIZE)).chunked(LOCK_BATCH).sumOf { ids ->
            try {
                finalizeBatch(ids, now)
            } catch (error: RuntimeException) {
                abortOnSharedFailure(error)
                // The entire transaction rolled back. Isolate faulty rows without delaying healthy ones.
                logger.warn("Retrying analysis batch individually, cause={}", error.javaClass.simpleName)
                ids.sumOf { id ->
                    try {
                        finalizeBatch(listOf(id), now)
                    } catch (failure: RuntimeException) {
                        abortOnSharedFailure(failure)
                        defer(id, now, failure)
                        0
                    }
                }
            }
        }

    // Leave rows due for the next scheduler tick. Splitting an outage or lock wait multiplies pressure.
    private fun abortOnSharedFailure(error: RuntimeException) {
        if (Thread.currentThread().isInterrupted || error is TransientDataAccessException ||
            error is DataAccessResourceFailureException || error is InvalidDataAccessResourceUsageException ||
            error is TransactionException) throw error
    }

    private fun AnalysisObservationEntity.isDue(now: LocalDateTime) =
        finalizedAt == null && maturesAt <= now && finalizationRetryAt?.let { it > now } != true

    private fun finalizeBatch(ids: List<String>, now: LocalDateTime): Int = checkNotNull(transaction.execute {
        val locked = store.lockDue(ids, now)
        if (locked.isEmpty()) return@execute 0
        store.complete(store.totals(locked).map(::outcome), now)
        locked.size
    })

    private fun outcome(sales: WindowTotals): FinalizedOutcome {
        val id = sales.id
        if (sales.orders == 0L) return FinalizedOutcome(id, 0)
        if (sales.metric.retentionDay != null) return FinalizedOutcome(id, 1)
        if (sales.metric != PrimaryMetric.NET_REVENUE_PER_USER) return FinalizedOutcome(id, sales.orders)
        if (sales.orders != sales.priced) return FinalizedOutcome(id, null, "MISSING_OR_MIXED_CURRENCY")
        return try {
            FinalizedOutcome(id, (sales.gross - sales.refunded).longValueExact())
        } catch (_: ArithmeticException) {
            FinalizedOutcome(id, null, "REVENUE_OUT_OF_RANGE")
        }
    }

    private fun defer(id: String, now: LocalDateTime, error: RuntimeException) {
        logger.warn("Analysis finalization failed: observation={}, cause={}", id, error.javaClass.simpleName)
        try {
            transaction.executeWithoutResult {
                val row = observations.lock(id) ?: return@executeWithoutResult
                if (!row.isDue(now)) return@executeWithoutResult
                row.finalizationAttempts = (row.finalizationAttempts + 1).coerceAtMost(8)
                val retryFrom = maxOf(now, LocalDateTime.now(ZoneOffset.UTC))
                row.finalizationRetryAt = retryFrom.plusSeconds(minOf(3600L, 30L shl (row.finalizationAttempts - 1)))
            }
        } catch (retryError: RuntimeException) {
            abortOnSharedFailure(retryError)
            logger.warn("Unable to persist analysis retry: observation={}, cause={}", id, retryError.javaClass.simpleName)
        }
    }

    private companion object {
        const val PAGE_SIZE = 500
        const val LOCK_BATCH = 125
    }
}
