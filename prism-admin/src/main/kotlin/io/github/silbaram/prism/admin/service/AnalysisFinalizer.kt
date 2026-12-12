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
    @Scheduled(fixedDelayString = "\${prism.analysis.finalization-interval-ms:30000}")
    fun tick() { if (enabled) finalizeDue() }

    private fun outcome(experiment: ExperimentEntity, row: AnalysisObservationEntity, plan: AnalysisPlanEntity): Long? {
        val metric = plan.primaryMetric
        if (metric != PrimaryMetric.NET_REVENUE_PER_USER) {
            val count = conversions.countWindowConversions(experiment.key, row.userId, row.variant,
                experiment.goalEventName, metric.windowStart(row.exposedAt), row.outcomeEndsAt)
            return if (metric.retentionDay == null) count else minOf(1L, count)
        }
        val sales = conversions.windowSales(experiment.key, row.userId, row.variant, experiment.goalEventName,
            row.exposedAt, row.outcomeEndsAt, requireNotNull(plan.revenueCurrency))
        if (sales.orders != sales.priced) {
            row.invalidReason = "MISSING_OR_MIXED_CURRENCY"
            return null
        }
        if (sales.orders == 0L) return 0
        // Freeze only reversals that occurred before the predeclared collection deadline.
        val refunds = conversions.windowRefunds(experiment.key, row.userId, row.variant, experiment.goalEventName,
            row.exposedAt, row.outcomeEndsAt, row.maturesAt) ?: BigDecimal.ZERO
        return try {
            (requireNotNull(sales.gross) - refunds).longValueExact()
        } catch (_: ArithmeticException) {
            row.invalidReason = "REVENUE_OUT_OF_RANGE"
            null
        }
    }

    fun finalizeDue(now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)): Int {
        var count = 0
        observations.due(now, PageRequest.of(0, 500)).forEach { id ->
            try {
                val finalized = transaction.execute {
                    val row = observations.lock(id) ?: return@execute false
                    if (row.finalizedAt != null || row.maturesAt > now || row.finalizationRetryAt?.let { it > now } == true) return@execute false
                    val experiment = experiments.findById(row.experimentId).orElseThrow()
                    row.outcomeValue = outcome(experiment, row, plans.findById(row.experimentId).orElseThrow())
                    row.finalizedAt = now
                    row.finalizationRetryAt = null
                    row.finalizationAttempts = 0
                    true
                }
                if (finalized == true) count++ // Count only committed results.
            } catch (error: RuntimeException) {
                if (Thread.currentThread().isInterrupted) throw error
                logger.warn("Analysis finalization failed: observation={}, cause={}", id, error.javaClass.simpleName)
                // Back off durably so 500 broken rows cannot permanently starve later healthy rows.
                try {
                    transaction.executeWithoutResult {
                        val row = observations.lock(id) ?: return@executeWithoutResult
                        if (row.finalizedAt != null || row.finalizationRetryAt?.let { it > now } == true) return@executeWithoutResult
                        row.finalizationAttempts = (row.finalizationAttempts + 1).coerceAtMost(8)
                        // Earlier rows may have taken longer than the retry delay since the batch cutoff.
                        val retryFrom = maxOf(now, LocalDateTime.now(ZoneOffset.UTC))
                        row.finalizationRetryAt = retryFrom.plusSeconds(minOf(3600L, 30L shl (row.finalizationAttempts - 1)))
                    }
                } catch (retryError: RuntimeException) {
                    if (Thread.currentThread().isInterrupted) throw retryError
                    logger.warn("Unable to persist analysis retry: observation={}, cause={}", id, retryError.javaClass.simpleName)
                }
            }
        }
        return count
    }
}
