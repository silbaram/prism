package io.github.silbaram.prism.api.traffic

import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.stereotype.Component
import org.springframework.transaction.CannotCreateTransactionException
import java.time.Duration
import java.util.concurrent.Semaphore

@ConfigurationProperties("prism.assignment")
data class AssignmentLimits(
    val maxInFlight: Int = 36,
    val writers: Int = 4,
    val queueCapacity: Int = 32,
    val queueTimeout: Duration = Duration.ofMillis(500),
    val writeTimeoutSeconds: Int = 3
) {
    init {
        require(maxInFlight > 0 && writers > 0) { "Assignment concurrency limits must be positive" }
        require(writeTimeoutSeconds > 0) { "Assignment write timeout must be positive" }
        require(queueCapacity in 1..32) { "Assignment queue capacity must be between 1 and 32" }
        require(queueTimeout in Duration.ofMillis(1)..Duration.ofMinutes(1)) {
            "Assignment queue timeout must be between 1ms and 1m"
        }
    }
}

internal enum class Rejection { IN_FLIGHT, QUEUE_FULL, QUEUE_TIMEOUT, INTERRUPTED, CONNECTION, WRITE_CONTENTION }

internal class AssignmentBusy(val reason: Rejection) : RuntimeException("Assignment unavailable", null, false, false)

/** Limit the entire request, including the definition lookup, before competing for JDBC connections. */
@Component
class AssignmentAdmission(limits: AssignmentLimits, registry: MeterRegistry) {
    private val permits = Semaphore(limits.maxInFlight)
    private val rejected = Rejection.entries.associateWith {
        registry.counter("prism.assignment.rejected", "reason", it.name.lowercase())
    }

    init {
        registry.gauge("prism.assignment.inflight", permits) {
            (limits.maxInFlight - it.availablePermits()).toDouble()
        }
    }

    fun <T> execute(action: () -> T): T {
        if (!permits.tryAcquire()) reject(Rejection.IN_FLIGHT)
        try {
            return action()
        } catch (e: AssignmentBusy) {
            reject(e.reason)
        } catch (_: CannotGetJdbcConnectionException) {
            reject(Rejection.CONNECTION)
        } catch (_: CannotCreateTransactionException) {
            reject(Rejection.CONNECTION)
        } finally {
            permits.release()
        }
    }

    private fun reject(reason: Rejection): Nothing {
        rejected.getValue(reason).increment()
        throw AssignmentBusy(reason)
    }
}
