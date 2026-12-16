package io.github.silbaram.prism.api

import io.github.silbaram.prism.api.event.DirectConversionWriter
import io.github.silbaram.prism.api.event.DirectExposureWriter
import io.github.silbaram.prism.api.event.EventIngestionService
import io.github.silbaram.prism.api.pipeline.PipelineProperties
import io.github.silbaram.prism.common.rest.dto.event.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.dao.CannotAcquireLockException
import java.time.Instant
import java.util.UUID

class DirectIngestionTest {
    @Test fun `storage failure keeps committed exposures and retries only outstanding conversions in original order`() {
        val exposures = mockk<DirectExposureWriter>()
        val conversions = mockk<DirectConversionWriter>()
        val ingestion = EventIngestionService(
            transactionManager = mockk(), entityManager = mockk(), receipts = mockk(),
            exposureWriter = exposures, conversionWriter = conversions, impressions = mockk(),
            conversions = mockk(), experiments = mockk(), outbox = mockk(), pipeline = PipelineProperties(),
            populationExposures = mockk(), populationConversions = mockk(), policies = mockk(), analysis = mockk()
        )
        val seen = listOf("alice", "bob").map { user ->
            ClientEvent(UUID.randomUUID().toString(), "exposure", user, "checkout", "A",
                Instant.now().toString(), "a".repeat(64))
        }
        val purchases = seen.map { it.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
            exposureEventId = it.eventId, eventName = "order") }
        every { exposures.write(seen) } returns seen.map { EventResult(it.eventId, EventStatus.ACCEPTED) }
        every { conversions.write(purchases) } throws CannotAcquireLockException("busy")

        val events = listOf(purchases[0], seen[0], purchases[1], seen[1])
        val results = ingestion.ingest(events).results
        assertEquals(events.map { it.eventId }, results.map { it.eventId })
        assertEquals(listOf(EventStatus.RETRY, EventStatus.ACCEPTED, EventStatus.RETRY, EventStatus.ACCEPTED),
            results.map { it.status })
        verify(exactly = 1) { conversions.write(any()) }
    }
}
