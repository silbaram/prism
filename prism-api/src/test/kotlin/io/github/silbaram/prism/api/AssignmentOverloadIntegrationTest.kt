package io.github.silbaram.prism.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.api.event.EventIngestionService
import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventStatus
import io.github.silbaram.prism.api.traffic.AssignmentAdmission
import io.github.silbaram.prism.api.traffic.AssignmentLimits
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.VariantEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import io.github.silbaram.prism.sdk.EvaluationMode
import io.github.silbaram.prism.sdk.PrismClient
import io.github.silbaram.prism.sdk.PrismClientOptions
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "prism.api.keys=prism-overload-test-key-0123456789abcdef",
    "prism.assignment.max-in-flight=1", "prism.assignment.writers=1",
    "prism.assignment.queue-capacity=2", "prism.assignment.queue-timeout=300ms",
    "spring.datasource.url=jdbc:h2:mem:assignment-overload;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.datasource.hikari.maximum-pool-size=1", "spring.datasource.hikari.connection-timeout=500",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never"
])
class AssignmentOverloadIntegrationTest {
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var experiments: ExperimentRepository
    @Autowired lateinit var impressions: ImpressionLogRepository
    @Autowired lateinit var admission: AssignmentAdmission
    @Autowired lateinit var limits: AssignmentLimits
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var registry: MeterRegistry
    @Autowired lateinit var ingestion: EventIngestionService

    @Test fun `a saturated DIRECT batch waits for a connection only once and preserves validation results`() {
        val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "u", "busy", "A",
            Instant.now().toString(), "a".repeat(64))
        val other = exposure.copy(eventId = UUID.randomUUID().toString(), userId = "other")
        val purchase = exposure.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
            exposureEventId = exposure.eventId, eventName = "order")
        val invalid = other.copy(eventId = "invalid")
        val timeouts = registry.get("hikaricp.connections.timeout").counter()
        val before = timeouts.count()
        val events = listOf(purchase, exposure, other, invalid)
        val results = dataSource.connection.use { ingestion.ingest(events).results }
        assertEquals(events.map { it.eventId }, results.map { it.eventId })
        assertEquals(listOf(EventStatus.RETRY, EventStatus.RETRY, EventStatus.RETRY, EventStatus.REJECTED),
            results.map { it.status })
        assertEquals(1.0, timeouts.count() - before)
    }

    @Test fun `HTTP and SDK fail closed on saturation then recover without a phantom exposure`() {
        assertEquals(AssignmentLimits(1, 1, 2, Duration.ofMillis(300)), limits)
        experiments.saveAndFlush(ExperimentEntity(key = "checkout", description = "", goalEventName = "order",
            status = ExperimentStatus.ACTIVE).apply { addVariant(VariantEntity(name = "A", weight = 100)) })
        val base = "http://127.0.0.1:${environment.getProperty("local.server.port")}"
        val key = "prism-overload-test-key-0123456789abcdef"
        val mapper = jacksonObjectMapper()
        HttpClient.newHttpClient().use { http ->
            fun assign(user: String, apiKey: String = key): HttpResponse<String> {
                val body = mapper.writeValueAsString(mapOf("experimentKey" to "checkout", "userId" to user))
                val request = HttpRequest.newBuilder(URI.create("$base/v1/assign")).timeout(Duration.ofSeconds(8))
                    .header("X-Prism-Api-Key", apiKey).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build()
                return http.send(request, HttpResponse.BodyHandlers.ofString())
            }
            fun assertBusy(response: HttpResponse<String>) {
                assertEquals(503, response.statusCode(), response.body())
                assertEquals("1", response.headers().firstValue("Retry-After").orElse(""))
                assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
                val body = mapper.readTree(response.body())
                assertEquals("ASSIGNMENT_BUSY", body["code"].asText())
                assertFalse(body.has("variant") || body.has("remoteImpressionId"))
            }
            admission.execute {
                assertEquals(401, assign("unauthorized", "wrong").statusCode())
                assertEquals(400, assign("").statusCode())
                assertBusy(assign("over-capacity"))
                PrismClient(base, options = PrismClientOptions(evaluationMode = EvaluationMode.REMOTE, apiKey = key)).use { sdk ->
                    val result = sdk.assign("remote", "checkout")
                    assertNull(result.variant)
                    assertNull(result.remoteImpressionId)
                    assertNotEquals("0000", result.resultCode)
                }
            }
            dataSource.connection.use { assertBusy(assign("no-connection")) }
            assertEquals(0L, impressions.count())
            assertEquals(2.0, registry.get("prism.assignment.rejected").tag("reason", "in_flight").counter().count())
            assertEquals(1.0, registry.get("prism.assignment.rejected").tag("reason", "connection").counter().count())
            assertEquals(0.0, registry.get("prism.assignment.inflight").gauge().value())
            val recovered = assign("recovered")
            assertEquals(200, recovered.statusCode())
            val row = impressions.findAll().single()
            assertEquals("recovered", row.userId)
            assertEquals(row.id, mapper.readTree(recovered.body())["remoteImpressionId"].asLong())
        }
    }
}
