package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import java.math.BigDecimal
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.*

@Service
class AnalysisFinalizer(private val observations: AnalysisObservationRepository, private val experiments: ExperimentRepository,
                        private val conversions: ConversionLogRepository, private val plans: AnalysisPlanRepository,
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
                if (Thread.currentThread().isInterrupted) throw error
                // The entire transaction rolled back. Isolate faulty rows without delaying healthy ones.
                logger.warn("Retrying analysis batch individually, cause={}", error.javaClass.simpleName)
                ids.sumOf { id ->
                    try {
                        finalizeBatch(listOf(id), now)
                    } catch (failure: RuntimeException) {
                        if (Thread.currentThread().isInterrupted) throw failure
                        defer(id, now, failure)
                        0
                    }
                }
            }
        }

    private fun AnalysisObservationEntity.isDue(now: LocalDateTime) =
        finalizedAt == null && maturesAt <= now && finalizationRetryAt?.let { it > now } != true

    private fun finalizeBatch(ids: List<String>, now: LocalDateTime): Int = checkNotNull(transaction.execute {
        // Lock before the first snapshot read. Concurrent event writers use the same observation locks.
        val rows = observations.lockBatch(ids).filter { it.isDue(now) }
        rows.groupBy { it.experimentId }.forEach { (id, group) ->
            val experiment = experiments.findById(id).orElseThrow()
            val plan = plans.findById(id).orElseThrow()
            val keys = group.map { it.id }
            val totals = conversions.windowTotals(keys, experiment.key, experiment.goalEventName,
                (plan.primaryMetric.retentionDay ?: 0) * 24, plan.revenueCurrency).associateBy { it.observationId }
            val refunds = if (plan.primaryMetric == PrimaryMetric.NET_REVENUE_PER_USER && totals.isNotEmpty())
                conversions.windowRefunds(keys, experiment.key, experiment.goalEventName)
                    .associate { it.observationId to it.refunded }
            else emptyMap()

            for (row in group) {
                val events = totals[row.id]
                row.outcomeValue = when {
                    events == null -> 0L
                    plan.primaryMetric.retentionDay != null -> 1L
                    plan.primaryMetric == PrimaryMetric.NET_REVENUE_PER_USER ->
                        netRevenue(row, events, refunds[row.id] ?: BigDecimal.ZERO)
                    else -> events.orders
                }
                row.finalizedAt = now
                row.finalizationRetryAt = null
                row.finalizationAttempts = 0
            }
        }
        rows.size
    })

    private fun netRevenue(row: AnalysisObservationEntity, sales: WindowTotals, refunds: BigDecimal): Long? {
        if (sales.orders != sales.priced) {
            row.invalidReason = "MISSING_OR_MIXED_CURRENCY"
            return null
        }
        return try {
            (requireNotNull(sales.gross) - refunds).longValueExact()
        } catch (_: ArithmeticException) {
            row.invalidReason = "REVENUE_OUT_OF_RANGE"
            null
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
            if (Thread.currentThread().isInterrupted) throw retryError
            logger.warn("Unable to persist analysis retry: observation={}, cause={}", id, retryError.javaClass.simpleName)
        }
    }

    private companion object {
        const val PAGE_SIZE = 500
        const val LOCK_BATCH = 64
    }
}
