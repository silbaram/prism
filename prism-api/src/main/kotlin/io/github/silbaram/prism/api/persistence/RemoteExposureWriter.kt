package io.github.silbaram.prism.api.persistence

import io.github.silbaram.prism.api.traffic.AssignmentBusy
import io.github.silbaram.prism.api.traffic.AssignmentLimits
import io.github.silbaram.prism.api.traffic.Rejection
import io.github.silbaram.prism.api.traffic.application.port.out.AssignmentDefinition
import io.github.silbaram.prism.api.traffic.application.port.out.RecordImpressionPort
import io.github.silbaram.prism.core.model.AnalysisWindow
import io.github.silbaram.prism.infrastructure.analysis.ObservationWriter
import io.github.silbaram.prism.infrastructure.analysis.newObservation
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Statement
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class RemoteExposure(
    val key: String, val variant: String, val user: String, val window: AnalysisWindow?,
    val at: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)
)

/** Callers share a commit only when writes overlap. No timer, background worker or early acknowledgement. */
@Component
internal class RemoteExposureWriter(
    private val store: RemoteExposureStore,
    private val limits: AssignmentLimits,
    registry: MeterRegistry
) : RecordImpressionPort {
    private class Pending(val exposure: RemoteExposure, val deadline: Long) {
        val id = CompletableFuture<Long>()
        var claimed = false
    }

    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val waiting = LinkedHashSet<Pending>()
    private var active = 0
    private val timeoutNanos = limits.queueTimeout.toNanos()

    init {
        registry.gauge("prism.assignment.queued", this) { it.lock.withLock { it.waiting.size.toDouble() } }
        registry.gauge("prism.assignment.writers", this) { it.lock.withLock { it.active.toDouble() } }
    }

    override fun recordImpression(definition: AssignmentDefinition, variantName: String, userId: String): Long {
        val exposure = RemoteExposure(definition.experiment.key, variantName, userId, definition.window)
        // An existing transaction must keep its own thread and connection.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return store.insert(listOf(exposure)).single()
        }

        val request = Pending(exposure, System.nanoTime() + timeoutNanos)
        val group = claim(request)
        if (group.isNotEmpty()) {
            try {
                commit(group)
            } finally {
                lock.withLock {
                    active--
                    if (waiting.isNotEmpty()) available.signalAll()
                }
            }
        }
        // A peer may already have started committing this request. Never report a timeout for such a write.
        return try {
            request.id.join()
        } catch (failure: CompletionException) {
            throw failure.cause ?: failure
        }
    }

    /** Only unclaimed work can expire. Claiming and cancellation share the same lock, never held for I/O. */
    private fun claim(request: Pending): List<Pending> = lock.withLock {
        if (Thread.currentThread().isInterrupted) throw AssignmentBusy(Rejection.INTERRUPTED)
        if (active < limits.writers && waiting.isEmpty()) {
            active++
            return listOf(request)
        }
        if (waiting.size >= limits.queueCapacity) throw AssignmentBusy(Rejection.QUEUE_FULL)
        waiting.add(request)
        try {
            while (!request.claimed) {
                val now = System.nanoTime()
                val remaining = request.deadline - now
                if (remaining <= 0) throw AssignmentBusy(Rejection.QUEUE_TIMEOUT)
                if (active < limits.writers) {
                    // Expired callers remove themselves when they wake. Never include them in a late drain.
                    val group = waiting.filter { it.deadline - now > 0 }
                    for (item in group) {
                        waiting.remove(item)
                        item.claimed = true
                    }
                    active++
                    return group
                }
                try {
                    available.awaitNanos(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    if (!request.claimed) throw AssignmentBusy(Rejection.INTERRUPTED)
                }
            }
            return emptyList()
        } finally {
            waiting.remove(request)
        }
    }

    private fun commit(group: List<Pending>) {
        try {
            val ids = store.insert(group.map { it.exposure })
            group.forEachIndexed { index, pending -> pending.id.complete(ids[index]) }
        } catch (failure: Throwable) {
            // Isolate bad data after rollback. Splitting lock waits into N retries amplifies overload.
            when {
                group.size > 1 && failure is DataIntegrityViolationException ->
                    group.forEach { commit(listOf(it)) }
                failure is PessimisticLockingFailureException || failure is QueryTimeoutException ||
                    failure is TransactionTimedOutException ->
                    group.forEach { it.id.completeExceptionally(AssignmentBusy(Rejection.WRITE_CONTENTION)) }
                else -> group.forEach { it.id.completeExceptionally(failure) }
            }
        }
    }
}

@Component
internal class RemoteExposureStore(
    private val jdbc: JdbcTemplate,
    private val observations: ObservationWriter,
    transactionManager: PlatformTransactionManager,
    limits: AssignmentLimits
) {
    private val transaction = TransactionTemplate(transactionManager).apply { timeout = limits.writeTimeoutSeconds }

    fun insert(rows: List<RemoteExposure>): List<Long> = checkNotNull(transaction.execute { insertRows(rows) })

    private fun insertRows(rows: List<RemoteExposure>): List<Long> {
        val sql = "INSERT INTO log_impression (experiment_key,variant,user_id,timestamp) VALUES " +
            rows.joinToString { "(?,?,?,?)" }
        val ids = jdbc.execute(ConnectionCallback { connection ->
            connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { statement ->
                // Manually created statements do not inherit JdbcTemplate's transaction deadline.
                DataSourceUtils.applyTransactionTimeout(statement, requireNotNull(jdbc.dataSource))
                var index = 1
                for (row in rows) {
                    statement.setString(index++, row.key)
                    statement.setString(index++, row.variant)
                    statement.setString(index++, row.user)
                    statement.setTimestamp(index++, Timestamp.from(row.at.toInstant(ZoneOffset.UTC)))
                }
                check(statement.executeUpdate() == rows.size)
                statement.generatedKeys.use { keys ->
                    // Do not assume the server uses consecutive auto-increment values.
                    List(rows.size) { check(keys.next()); keys.getLong(1) }.also { check(!keys.next()) }
                }
            }
        })!!
        // Acquiring observation locks in stable order avoids opposite-order waits between two batches.
        val enrolled = rows.mapIndexedNotNull { index, row ->
            row.window?.newObservation(ids[index], row.user, row.variant, row.at)
        }.sortedBy { it.id }
        observations.enrollBatch(enrolled)
        return ids
    }
}
