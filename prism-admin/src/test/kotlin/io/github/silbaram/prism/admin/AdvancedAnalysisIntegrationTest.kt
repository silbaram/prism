package io.github.silbaram.prism.admin

import io.github.silbaram.prism.infrastructure.analysis.ObservationFinalizationStore
import io.github.silbaram.prism.admin.service.*
import io.github.silbaram.prism.admin.service.dto.*
import io.github.silbaram.prism.api.event.DirectConversionWriter
import io.github.silbaram.prism.api.event.DirectExposureWriter
import io.github.silbaram.prism.api.event.EventIngestionService
import io.github.silbaram.prism.api.pipeline.PipelineConfiguration
import io.github.silbaram.prism.common.rest.dto.event.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import java.net.*
import java.net.http.*
import java.time.*
import java.util.UUID
import java.util.concurrent.*

@SpringBootTest(classes = [PrismAdminApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.servlet.context-path=/prism", "prism.admin.username=admin", "prism.schedule.enabled=false", "prism.analysis.finalization-enabled=false",
    "prism.admin.password-hash=\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS",
    "spring.datasource.url=jdbc:h2:mem:advanced-analysis;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never", "spring.jpa.properties.hibernate.show_sql=false"
])
@Import(EventIngestionService::class, DirectExposureWriter::class, DirectConversionWriter::class, PipelineConfiguration::class)
class AdvancedAnalysisIntegrationTest {
    @Autowired lateinit var experiments: ExperimentRepository
    @Autowired lateinit var experimentService: ExperimentService
    @Autowired lateinit var sampleProgress: SampleProgressService
    @Autowired lateinit var reviews: ReleaseReviewService
    @Autowired lateinit var plans: AnalysisPlanRepository
    @Autowired lateinit var planService: AnalysisPlanService
    @Autowired lateinit var observations: AnalysisObservationRepository
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean lateinit var snapshotReader: AnalysisSnapshotReader
    @Autowired lateinit var analytics: AdvancedAnalysisService
    @Autowired lateinit var store: ObservationFinalizationStore
    @Autowired lateinit var finalizer: AnalysisFinalizer
    @Autowired lateinit var ingestion: EventIngestionService
    @Autowired lateinit var impressions: ImpressionLogRepository
    @Autowired lateinit var conversions: ConversionLogRepository
    @Autowired lateinit var receipts: EventReceiptRepository
    @Autowired lateinit var changes: ExperimentChangeRepository
    @Autowired lateinit var environment: Environment

    @Autowired lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager

    private fun finalizerWithFailedLookup(id: Long): AnalysisFinalizer {
        val affected = observations.findAll().filter { it.experimentId == id }.map { it.id }.toSet()
        val failing = io.mockk.mockk<ObservationFinalizationStore>()
        io.mockk.every { failing.lockDue(any(), any()) } answers { store.lockDue(firstArg(), secondArg()) }
        io.mockk.every { failing.totals(any()) } answers {
            val ids = firstArg<List<String>>()
            check(ids.none { it in affected }) { "Experiment lookup unavailable" }
            store.totals(ids)
        }
        io.mockk.every { failing.complete(any(), any()) } answers { store.complete(firstArg(), secondArg()) }
        return AnalysisFinalizer(observations, failing, transactionManager, true)
    }

    @BeforeEach fun reset() {
        observations.deleteAll(); plans.deleteAll(); conversions.deleteAll(); impressions.deleteAll()
        receipts.deleteAll(); experiments.deleteAll(); changes.deleteAll()
    }
    private fun create() = experimentService.createExperiment(ExperimentCreateDto("advanced", "", "purchase",
        listOf(VariantDto("A", 50), VariantDto("B", 50))))

    @ParameterizedTest @ValueSource(booleans = [true, false])
    fun `count plan freezes repeated attributed events per user and gates the Welch interval`(endBeforeMaturity: Boolean) {
        val id = create().id!!
        withAdmin { http, url ->
            val path = "$url/admin/experiments/$id/analysis"
            val form = http.send(HttpRequest.newBuilder(URI.create(path)).GET().build(), HttpResponse.BodyHandlers.ofString()).body()
            assertTrue(form.contains("value=\"EVENTS_PER_USER\""), form)
            val token = Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(form)!!.groupValues[1]
            val fields = "_csrf=" + URLEncoder.encode(token, Charsets.UTF_8) +
                "&controlVariant=A&outcomeHours=1&latenessHours=1&primaryMetric=EVENTS_PER_USER&direction=DECREASE"
            fun save(extra: String) = http.send(HttpRequest.newBuilder(URI.create("$path/plan"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(fields + extra)).build(), HttpResponse.BodyHandlers.ofString()).statusCode()
            assertEquals(400, save("&sampleDesignEnabled=true"))
            assertEquals(302, save(""))
        }
        assertEquals(PrimaryMetric.EVENTS_PER_USER, plans.findById(id).orElseThrow().primaryMetric)
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = (0 until 20).map { i -> ClientEvent(UUID.randomUUID().toString(), "exposure", "u-$i",
            "advanced", if (i < 10) "A" else "B", start.toString(), "a".repeat(64)) }
        fun goal(user: ClientEvent, seconds: Long) = user.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
            exposureEventId = user.eventId, eventName = "purchase", timestamp = start.plusSeconds(seconds).toString())
        // Ten exposed users in each arm. Five B users order twice each, the other fifteen never order.
        val orders = users.takeLast(5).flatMap { listOf(goal(it, 0), goal(it, 60)) }
        val events = orders + users + goal(users.first(), 3600) + users.first().copy(eventId = UUID.randomUUID().toString())
        assertTrue(ingestion.ingest(events).results.all { it.status == EventStatus.ACCEPTED })
        assertEquals(EventStatus.DUPLICATE, ingestion.ingest(listOf(orders.first())).results.single().status)
        assertEquals(20, analytics.report(id).pendingUsers)
        fun end() = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        val ended = if (endBeforeMaturity) end() else null
        if (ended != null) {
            val waiting = reviews.review(ended)
            assertEquals(20L, waiting.pending)
            assertTrue(waiting.eligible.isEmpty())
        }
        assertNull(analytics.report(id).metricResults.last().interval)
        assertEquals(20, finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(7200), ZoneOffset.UTC)))
        if (!endBeforeMaturity) assertNull(analytics.report(id).metricResults.last().interval)
        val reviewed = reviews.review(ended ?: end())
        assertTrue("B" in reviewed.eligible, reviewed.toString())
        assertEquals(1.0, reviewed.rows.single { it.variant == "B" }.difference)
        assertEquals(MetricDirection.DECREASE, reviewed.direction)
        assertEquals(listOf("B"), reviewed.deteriorated)
        assertThrows(IllegalArgumentException::class.java) { reviewed.approve("B", " ") }
        assertEquals("점검", reviewed.approve("B", " 점검 ").exceptionReason)
        assertNull(reviewed.approve("A", null).exceptionReason)
        val report = analytics.report(id)
        val control = report.metricResults.single { it.variant == "A" }
        val treatment = report.metricResults.single { it.variant == "B" }
        assertEquals(10L, control.users)
        assertEquals(0.0, control.mean)
        assertEquals(10L, treatment.users)
        assertEquals(1.0, treatment.mean)
        assertEquals(1.0, treatment.difference)
        // Welch reduces to t(9) with standard error 1/3 for this sample.
        assertEquals(1 - 2.262157 / 3, treatment.interval!!.lower, 1e-6)
        assertEquals(1 + 2.262157 / 3, treatment.interval.upper, 1e-6)
        withAdmin { http, url ->
            for (suffix in listOf("", "/analysis")) {
                val page = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/$id$suffix")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                assertEquals(200, page.statusCode(), page.body())
                assertTrue(page.body().contains("차이의 95% 신뢰구간 (회/명)"), page.body())
                assertTrue(page.body().contains("0.246 ~ 1.754"), page.body())
                assertFalse(page.body().contains("그룹 간 전환율 검정"))
            }
        }
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(goal(users.last(), 90))).results.single().status)
        val late = analytics.report(id)
        assertEquals(1L, late.invalidUsers)
        assertFalse(late.available)
        assertNull(late.metricResults.last().interval)
    }

    private fun cohort(start: Instant) = List(20) { i ->
        ClientEvent(UUID.randomUUID().toString(), "exposure", "cohort-$i", "advanced",
            if (i < 10) "A" else "B", start.toString(), "a".repeat(64))
    }

    private fun goal(user: ClientEvent, seconds: Long, money: Revenue? = null) =
        user.copy(eventId = UUID.randomUUID().toString(), type = "conversion", exposureEventId = user.eventId,
            eventName = "purchase", timestamp = Instant.parse(user.timestamp).plusSeconds(seconds).toString(),
            extensions = if (money == null) emptyMap() else mapOf(Revenue.FIELD to money.metadata()))

    private fun ingest(events: List<ClientEvent>) {
        val results = ingestion.ingest(events).results
        assertTrue(results.all { it.status == EventStatus.ACCEPTED }, results.toString())
    }

    @ParameterizedTest @ValueSource(ints = [1, 7, 30])
    fun `retention uses a single day after first exposure and ignores repeats and out of window events`(day: Int) {
        val id = create().id!!
        val metric = PrimaryMetric.valueOf("RETENTION_D$day")
        val plan = planService.create(id, AnalysisPlanInput("A", 1, 0, primaryMetric = metric))
        assertEquals((day + 1) * 24, plan.outcomeHours)
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        val from = day * 86400L
        val until = from + 86400L
        val returned = users.take(3) + users.takeLast(7)
        ingest(users + returned.flatMap { listOf(goal(it, from), goal(it, until - 1)) } +
            goal(users[5], from - 1) + goal(users[5], until))
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        val close = LocalDateTime.ofInstant(start.plusSeconds(until), ZoneOffset.UTC)
        assertEquals(0, finalizer.finalizeDue(close.minusSeconds(1)))
        assertEquals(20, finalizer.finalizeDue(close))
        val reviewed = reviews.review(ended)
        assertEquals(40.0, reviewed.rows.last().difference)
        assertTrue("B" in reviewed.eligible, reviewed.toString())
        val report = analytics.report(id)
        assertEquals(70.0, report.metricResults.last().mean)
        assertNotNull(report.metricResults.last().interval)
        ingest(listOf(goal(users[5], from - 10), goal(users.last(), from + 10)))
        assertEquals(0, analytics.report(id).invalidUsers)
        ingest(listOf(goal(users[5], from + 10)))
        assertEquals(1, analytics.report(id).invalidUsers)
        assertTrue(reviews.review(ended).eligible.isEmpty())
    }

    @Test fun `revenue compares net amounts per exposed user and freezes refund cutoff`() {
        val id = create().id!!
        val input = AnalysisPlanInput("A", 1, 1, primaryMetric = PrimaryMetric.NET_REVENUE_PER_USER)
        assertThrows(IllegalArgumentException::class.java) { planService.create(id, input) }
        assertThrows(IllegalArgumentException::class.java) { planService.create(id, input.copy(revenueCurrency = "BAD")) }
        val plan = planService.create(id, input.copy(revenueCurrency = "USD"))
        assertEquals(168, plan.outcomeHours)
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        val order = goal(users.last(), 1, Revenue(3200, "USD"))
        val deadline = 169L * 3600
        fun refund(at: Long) = goal(users.last(), at, Revenue(500, "USD", order.eventId))
        ingest(users + order + refund(deadline - 1) + refund(deadline) + goal(users.first(), 168L * 3600, Revenue(1000, "USD")))
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        assertEquals(20, finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(deadline), ZoneOffset.UTC)))
        val review = reviews.review(ended)
        assertEquals(2.70, review.rows.last().difference!!, 1e-8)
        assertEquals("USD", review.differenceUnit)
        assertTrue("B" in review.eligible, review.toString())
        assertEquals(2.70, analytics.report(id).metricResults.last().mean!!, 1e-8)
        assertNotNull(analytics.report(id).metricResults.last().interval)
        withAdmin { http, url ->
            for (suffix in listOf("", "/analysis")) {
                val response = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/$id$suffix")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                assertEquals(200, response.statusCode(), response.body())
                assertTrue("USD/명" in response.body() && "2.700" in response.body())
            }
        }
        ingest(listOf(refund(deadline + 1)))
        assertEquals(0, analytics.report(id).invalidUsers)
        ingest(listOf(refund(deadline - 100)))
        assertEquals(1, analytics.report(id).invalidUsers)
        assertTrue(reviews.review(ended).eligible.isEmpty())
    }

    @Test fun `one batch keeps goals and currencies separate and sums partial refunds once per purchase`() {
        val salesId = create().id!!
        val countId = experimentService.createExperiment(ExperimentCreateDto("other", "", "activate",
            listOf(VariantDto("A", 50), VariantDto("B", 50)))).id!!
        planService.create(salesId, AnalysisPlanInput("A", primaryMetric = PrimaryMetric.NET_REVENUE_PER_USER,
            revenueCurrency = "USD"))
        planService.create(countId, AnalysisPlanInput("A", 1, 0, primaryMetric = PrimaryMetric.EVENTS_PER_USER))
        experimentService.startExperiment(salesId)
        experimentService.startExperiment(countId)
        val users = cohort(Instant.now().plusSeconds(1))
        val other = users.first().copy(experimentKey = "other", eventId = UUID.randomUUID().toString())
        val order = goal(users.first(), 1, Revenue(900, "USD"))
        ingest(users + other + order)
        ingest(listOf(
            goal(users.first(), 2, Revenue(100, "USD", order.eventId)),
            goal(users.first(), 3, Revenue(200, "USD", order.eventId)),
            goal(users.first(), 4, Revenue(500, "USD")),
            goal(users[1], 1, Revenue(400, "KRW")),
            goal(other, 1),
            goal(other, 2).copy(eventName = "activate"),
            goal(other, 3).copy(eventName = "activate")
        ) + users.drop(3).mapIndexed { index, user -> goal(user, 3, Revenue(100L + index, "USD")) })
        // Even a matching user and variant cannot make a conversion linked to another experiment eligible.
        val wrong = observations.findAll().single { it.experimentId == countId }
        conversions.saveAndFlush(ConversionLogEntity(experimentKey = "advanced", variant = "A", userId = other.userId,
            eventName = "purchase", impressionId = wrong.exposureId, timestamp = wrong.exposedAt.plusSeconds(1)))
        assertEquals(21, finalizer.finalizeDue(LocalDateTime.now(ZoneOffset.UTC).plusDays(10)))
        val rows = observations.findAll().associateBy { it.experimentId to it.userId }
        fun sale(i: Int) = rows.getValue(salesId to users[i].userId)
        assertEquals(2L, rows.getValue(countId to other.userId).outcomeValue)
        assertEquals(1100L, sale(0).outcomeValue)
        assertNull(sale(1).outcomeValue)
        assertEquals("MISSING_OR_MIXED_CURRENCY", sale(1).invalidReason)
        assertEquals(0L, sale(2).outcomeValue)
        for (i in 3..19) assertEquals(100L + i - 3, sale(i).outcomeValue)
    }

    @Test fun `missing and mixed order amounts block revenue decisions`() {
        val id = create().id!!
        planService.create(id, AnalysisPlanInput("A", primaryMetric = PrimaryMetric.NET_REVENUE_PER_USER, revenueCurrency = "KRW"))
        experimentService.startExperiment(id)
        val users = cohort(Instant.now())
        ingest(users + goal(users[0], 1) + goal(users.last(), 2, Revenue(500, "USD")))
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        assertEquals(20, finalizer.finalizeDue(LocalDateTime.now(ZoneOffset.UTC).plusDays(9)))
        assertEquals(2, analytics.report(id).invalidUsers)
        assertTrue(reviews.review(ended).eligible.isEmpty())
    }

    @Test fun `progress separates waiting and ready rows at exact deadlines and invalidates cached retry status`() {
        val id = create().id!!
        planService.create(id, AnalysisPlanInput("A", 1, 1))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val users = cohort(start).take(4)
        ingest(users)
        val now = LocalDateTime.ofInstant(start, ZoneOffset.UTC)
        val rows = observations.findAll()
        rows.forEachIndexed { i, row ->
            row.outcomeEndsAt = if (i == 0) now.plusHours(1) else now
            row.maturesAt = if (i < 2) row.outcomeEndsAt.plusHours(1) else now
            if (i == 3) row.finalizationRetryAt = now.plusHours(1)
        }
        observations.saveAllAndFlush(rows)
        val report = analytics.report(id)
        assertEquals(PendingObservations(1, 1, 1, 1), report.queue)
        assertEquals(4L, report.pendingUsers)
        val progress = observations.progress(id, now.plusHours(1))
        assertEquals(3L, progress.sumOf { it.ready })
        assertEquals(1L, progress.sumOf { it.collecting })
        assertEquals(0L, progress.sumOf { it.retrying })
        rows.last().finalizationRetryAt = now
        observations.saveAndFlush(rows.last())
        assertEquals(PendingObservations(1, 1, 2, 0), analytics.report(id).queue)
    }

    @Test fun `plain report uses unique converted users and a rolled back chunk isolates a failed experiment`() {
        val healthy = create().id!!
        val broken = experimentService.createExperiment(ExperimentCreateDto("unavailable", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50)))).id!!
        for (id in listOf(healthy, broken)) {
            planService.create(id, AnalysisPlanInput("A", 1, 0))
            experimentService.startExperiment(id)
        }
        val start = Instant.now().plusSeconds(1)
        val users = cohort(start)
        // The same user and variant in a second experiment must not inherit the first one's purchases.
        val other = users.first().copy(eventId = UUID.randomUUID().toString(), experimentKey = "unavailable")
        ingest(users + other + goal(users.first(), 1) + goal(users.first(), 2) + goal(users.last(), 60))
        val due = LocalDateTime.ofInstant(start.plusSeconds(3601), ZoneOffset.UTC)
            .truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        assertEquals(20, finalizerWithFailedLookup(broken).finalizeDue(due))
        val snapshot = analytics.report(healthy)
        assertEquals(listOf(10L, 10L), snapshot.groups.map { it.users })
        assertEquals(listOf(1L, 1L), snapshot.groups.map { it.conversions })
        assertEquals(2L, observations.findAll().single { it.experimentId == healthy && it.userId == other.userId }.outcomeValue)
        val retry = requireNotNull(observations.findAll().single { it.experimentId == broken }.finalizationRetryAt)
        assertEquals(due.plusSeconds(30), retry)
        assertEquals(0, finalizer.finalizeDue(retry.minusNanos(1_000)))
        assertEquals(1, finalizer.finalizeDue(retry))
        assertEquals(0L, observations.findAll().single { it.experimentId == broken }.outcomeValue)
    }

    @Test fun `a lock timeout is attempted only once and leaves every observation ready to recover`() {
        val id = create().id!!
        planService.create(id, AnalysisPlanInput("A", 1, 0))
        experimentService.startExperiment(id)
        val now = Instant.now().plusSeconds(1)
        ingest(cohort(now))
        val failing = io.mockk.mockk<ObservationFinalizationStore>()
        io.mockk.every { failing.lockDue(any(), any()) } throws org.springframework.dao.CannotAcquireLockException("blocked")
        val unavailable = AnalysisFinalizer(observations, failing, transactionManager, true)
        val cutoff = LocalDateTime.ofInstant(now.plusSeconds(3601), ZoneOffset.UTC)
        assertThrows(org.springframework.dao.CannotAcquireLockException::class.java) { unavailable.finalizeDue(cutoff) }
        io.mockk.verify(exactly = 1) { failing.lockDue(any(), any()) }
        assertTrue(observations.findAll().all { it.finalizationAttempts == 0 && it.finalizedAt == null })
        assertEquals(20, finalizer.finalizeDue(cutoff))
    }

    @Test fun `a stale batch cutoff never schedules failed rows for retry in the past`() {
        val experiment = create()
        planService.create(experiment.id!!, AnalysisPlanInput("A", 1, 1))
        experimentService.startExperiment(experiment.id!!)
        val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "slow-batch", "advanced", "A",
            Instant.now().minusSeconds(14400).toString(), "a".repeat(64))
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(exposure)).results.single().status)
        val unavailable = finalizerWithFailedLookup(experiment.id!!)
        val before = LocalDateTime.now(ZoneOffset.UTC)
        // Represents a cutoff captured before earlier rows spent two minutes processing.
        assertEquals(0, unavailable.finalizeDue(before.minusMinutes(2)))
        val failed = observations.findAll().single()
        assertNull(failed.finalizedAt)
        assertTrue(failed.finalizationRetryAt!! >= before.plusSeconds(30), failed.finalizationRetryAt.toString())
        assertEquals(0, finalizer.finalizeDue(LocalDateTime.now(ZoneOffset.UTC)))
        assertEquals(1, observations.findById(failed.id).orElseThrow().finalizationAttempts)
    }

    @Test fun `failed outcomes back off without aborting healthy work and recover after repair`() {
        fun experiment(key: String) = experimentService.createExperiment(ExperimentCreateDto(key, "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50)))).also {
            planService.create(it.id!!, AnalysisPlanInput("A", 1, 1))
            experimentService.startExperiment(it.id!!)
        }
        val broken = experiment("broken")
        experiment("healthy")
        val start = Instant.now().plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val events = (0 until 501).map { index ->
            val key = if (index < 500) "broken" else "healthy"
            ClientEvent(UUID.randomUUID().toString(), "exposure", "$key-$index", key, "A",
                start.plusSeconds(if (index < 500) 0 else 1).toString(), "a".repeat(64))
        }
        events.chunked(100).forEach { batch ->
            assertTrue(ingestion.ingest(batch).results.all { it.status == EventStatus.ACCEPTED })
        }
        val unavailable = finalizerWithFailedLookup(broken.id!!)
        val now = LocalDateTime.ofInstant(start.plusSeconds(10800), ZoneOffset.UTC)
        assertEquals(0, unavailable.finalizeDue(now)) // The first page contains 500 broken rows.
        assertEquals(1, unavailable.finalizeDue(now)) // Backoff makes room for the 501st, healthy row.
        val failed = observations.findAll().single { it.userId == "broken-0" }
        assertNull(failed.finalizedAt)
        assertNull(failed.outcomeValue)
        assertEquals(1, failed.finalizationAttempts)
        assertEquals(now.plusSeconds(30), failed.finalizationRetryAt)
        assertNotNull(observations.findAll().single { it.userId == "healthy-500" }.finalizedAt)
        assertEquals(0, finalizer.finalizeDue(now))
        assertEquals(1, observations.findById(failed.id).orElseThrow().finalizationAttempts)
        assertEquals(0, finalizer.finalizeDue(now.plusSeconds(29)))
        assertEquals(500, finalizer.finalizeDue(now.plusSeconds(30)))
        val repaired = observations.findById(failed.id).orElseThrow()
        assertEquals(0L, repaired.outcomeValue)
        assertNotNull(repaired.finalizedAt)
        assertNull(repaired.finalizationRetryAt)
        assertEquals(0, repaired.finalizationAttempts)
        assertTrue(observations.findAll().all { it.finalizedAt != null && it.finalizationRetryAt == null && it.finalizationAttempts == 0 })
    }

    @Test fun `nanosecond input uses persisted precision for repeated exposures and late conversion boundaries`() {
        val experiment = create()
        planService.create(experiment.id!!, AnalysisPlanInput("A", 1, 1))
        experimentService.startExperiment(experiment.id!!)
        val start = Instant.now().plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "precision", "advanced", "A",
            start.plusNanos(123456789).toString(), "a".repeat(64))
        val boundary = exposure.copy(eventId = UUID.randomUUID().toString(), userId = "boundary", timestamp = start.toString())
        assertTrue(ingestion.ingest(listOf(exposure, boundary)).results.all { it.status == EventStatus.ACCEPTED })
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(10800), ZoneOffset.UTC))
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(exposure.copy(eventId = UUID.randomUUID().toString()))).results.single().status)
        assertNull(observations.findAll().single { it.userId == "precision" }.invalidReason,
            "A repeat of the same occurred-at value must not become an earlier exposure after database rounding")
        val late = boundary.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
            timestamp = start.plusSeconds(3600).minusNanos(1).toString(), eventName = "purchase", exposureEventId = boundary.eventId)
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(late)).results.single().status)
        val row = observations.findAll().single { it.userId == "boundary" }
        val eligible = conversions.countWindowConversions("advanced", "boundary", "A", "purchase", row.exposedAt, row.outcomeEndsAt)
        assertEquals(if (eligible > 0) "LATE_CONVERSION_AFTER_FINALIZATION" else null, row.invalidReason,
            "Late-event guard must use the same timestamp precision as the persisted conversion query")
    }

    @Test fun `out of range baseline time is rejected without aborting a batch`() {
        val experiment = create()
        planService.create(experiment.id!!, AnalysisPlanInput("A"))
        experimentService.startExperiment(experiment.id!!)
        val event = ClientEvent(UUID.randomUUID().toString(), "exposure", "range", "advanced", "A", Instant.now().toString(), "a".repeat(64),
            analysis = ExposureAnalysisContext(baselineValue = 1.0, baselineMeasuredAt = "+1000000000-01-01T00:00:00Z"))
        val valid = event.copy(eventId = UUID.randomUUID().toString(), userId = "valid", analysis = null)
        assertEquals(listOf(EventStatus.REJECTED, EventStatus.ACCEPTED), ingestion.ingest(listOf(event, valid)).results.map { it.status })
        assertEquals(1, impressions.count())
    }

    @Test fun `multiple finalizers racing a conversion cannot leave an unflagged false outcome`() {
        val experiment = create()
        planService.create(experiment.id!!, AnalysisPlanInput("A", 1, 1))
        experimentService.startExperiment(experiment.id!!)
        val start = Instant.now().plusSeconds(1)
        val mature = LocalDateTime.ofInstant(start.plusSeconds(10800), ZoneOffset.UTC)
        val pool = Executors.newFixedThreadPool(3)
        try {
            repeat(12) { index ->
                val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "race-$index", "advanced", "A", start.toString(), "a".repeat(64))
                assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(exposure)).results.single().status)
                val goal = exposure.copy(eventId = UUID.randomUUID().toString(), type = "conversion", eventName = "purchase",
                    exposureEventId = exposure.eventId, timestamp = start.plusSeconds(60).toString())
                val gate = CountDownLatch(3)
                fun ready() { gate.countDown(); check(gate.await(10, TimeUnit.SECONDS)) }
                val first = pool.submit<Int> { ready(); finalizer.finalizeDue(mature) }
                val second = pool.submit<Int> { ready(); finalizer.finalizeDue(mature) }
                val events = if (index % 2 == 0) listOf(goal)
                    else listOf(goal, goal.copy(eventId = UUID.randomUUID().toString(), eventName = "view"))
                val writer = pool.submit<List<EventStatus>> { ready(); ingestion.ingest(events).results.map { it.status } }
                assertEquals(List(events.size) { EventStatus.ACCEPTED }, writer.get(15, TimeUnit.SECONDS))
                assertEquals(1, first.get(15, TimeUnit.SECONDS) + second.get(15, TimeUnit.SECONDS))
                val row = observations.findAll().single { it.userId == exposure.userId }
                assertNotNull(row.finalizedAt)
                assertTrue(row.outcomeValue == 1L || row.invalidReason == "LATE_CONVERSION_AFTER_FINALIZATION")
                assertEquals(1, conversions.countWindowConversions("advanced", row.userId, "A", "purchase", row.exposedAt, row.outcomeEndsAt))
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun `a planned draft can change its description without starting or unlocking its design`() {
        val experiment = create()
        planService.create(experiment.id!!, AnalysisPlanInput("A"))
        val update = ExperimentUpdateDto("advanced", "reviewed description", "purchase", ExperimentStatus.DRAFT,
            listOf(VariantDto("A", 50), VariantDto("B", 50)))
        val saved = experimentService.updateExperiment(experiment.id!!, experiments.findById(experiment.id!!).orElseThrow().editVersion, update)
        assertEquals(ExperimentStatus.DRAFT, saved.status)
        assertEquals("reviewed description", saved.description)
        assertTrue(saved.configurationLocked)
        assertThrows(IllegalArgumentException::class.java) {
            experimentService.updateExperiment(experiment.id!!, experiments.findById(experiment.id!!).orElseThrow().editVersion, update.copy(goalEventName = "changed-goal"))
        }
        withAdmin { http, url ->
            val page = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/${experiment.id}/edit")).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, page.statusCode())
            assertTrue(page.body().contains("action=\"/prism/admin/experiments/${experiment.id}\""), page.body())
            val option = Regex("<option[^>]*value=\"DRAFT\"[^>]*>").find(page.body())!!.value
            assertFalse(option.contains("disabled"), option)
        }
        experimentService.startExperiment(experiment.id!!)
        assertThrows(IllegalArgumentException::class.java) { experimentService.updateExperiment(experiment.id!!, experiments.findById(experiment.id!!).orElseThrow().editVersion, update) }
    }

    @Test fun `reports include every finalized page and finalization leaves its remaining batch pending`() {
        val experiment = create()
        planService.create(experiment.id!!, AnalysisPlanInput("A", 1, 1, mapOf("device" to listOf("mobile"))))
        experimentService.startExperiment(experiment.id!!)
        val start = Instant.now().plusSeconds(1)
        val events = (0 until 1002).map { index -> ClientEvent(UUID.randomUUID().toString(), "exposure", "page-$index", "advanced",
            if (index % 2 == 0) "A" else "B", start.toString(), "a".repeat(64),
            analysis = ExposureAnalysisContext(mapOf("device" to "mobile"))) }
        events.chunked(100).forEach { batch -> assertTrue(ingestion.ingest(batch).results.all { it.status == EventStatus.ACCEPTED }) }
        val mature = LocalDateTime.ofInstant(start.plusSeconds(10800), ZoneOffset.UTC)
        assertEquals(500, finalizer.finalizeDue(mature))
        assertEquals(502, analytics.report(experiment.id!!).pendingUsers)
        assertEquals(500, finalizer.finalizeDue(mature))
        assertEquals(2, finalizer.finalizeDue(mature))
        assertEquals(0, finalizer.finalizeDue(mature))
        org.mockito.Mockito.clearInvocations(snapshotReader)
        val coldStart = System.nanoTime()
        val report = analytics.report(experiment.id!!)
        val coldMillis = (System.nanoTime() - coldStart) / 1_000_000.0
        val warmStart = System.nanoTime()
        assertSame(report, analytics.report(experiment.id!!))
        val warmMillis = (System.nanoTime() - warmStart) / 1_000_000.0
        org.mockito.Mockito.verify(snapshotReader, org.mockito.Mockito.times(1)).load(experiment.id!!)
        println("Analysis report (1002 finalized users): cold=${coldMillis}ms warm=${warmMillis}ms; full scans=1 for 2 requests")
        assertTrue(report.available)
        assertEquals(0, report.pendingUsers)
        assertEquals(listOf(501L, 501L), report.groups.map { it.users })
        assertEquals(1002, report.segments.filter { it.value == "mobile" }.sumOf { it.group.users })
    }

    @Test fun `predeclared plan matures per user outcomes renders all analyses and blocks later label changes`() {
        val experiment = create()
        val cutoff = LocalDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0)
        val input = AnalysisPlanInput("A", 1, 1, mapOf("device" to listOf("mobile", "desktop")), true, cutoff, "7-day purchase count")
        planService.create(experiment.id!!, input)
        assertThrows(IllegalArgumentException::class.java) { planService.create(experiment.id!!, input) }
        experimentService.startExperiment(experiment.id!!)
        val start = Instant.now().plusSeconds(1)
        var unconverted: ClientEvent? = null
        for (variant in listOf("A", "B")) repeat(60) { index ->
            val x = if (index % 10 >= 5) 1.0 else 0.0
            val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "$variant-$index", "advanced", variant,
                start.toString(), "a".repeat(64), analysis = ExposureAnalysisContext(mapOf("device" to "mobile"), x,
                    cutoff.minusHours(1).toInstant(ZoneOffset.UTC).toString()))
            val converted = x == 1.0 || (variant == "B" && index % 10 == 4)
            val events = if (converted) listOf(exposure, exposure.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
                timestamp = start.plusSeconds(60).toString(), eventName = "purchase", exposureEventId = exposure.eventId, analysis = null)) else listOf(exposure)
            assertTrue(ingestion.ingest(events).results.all { it.status == EventStatus.ACCEPTED })
            assertTrue(ingestion.ingest(events).results.all { it.status == EventStatus.DUPLICATE })
            if (variant == "A" && index == 0) unconverted = exposure
        }
        assertEquals(120, analytics.report(experiment.id!!).pendingUsers)
        assertEquals(0, finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3600), ZoneOffset.UTC)))
        assertEquals(120, finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(10800), ZoneOffset.UTC)))
        val report = analytics.report(experiment.id!!)
        assertTrue(report.available, report.message)
        assertEquals(listOf(60L, 60L), report.groups.map { it.users })
        assertEquals(listOf(30L, 36L), report.groups.map { it.conversions })
        assertNotNull(report.comparisons.single().sequential)
        assertTrue(report.comparisons.single().bayesian!!.probabilityBetter > 0.5)
        assertTrue(report.comparisons.single().cuped!!.available)
        assertEquals(120, report.segments.filter { it.value == "mobile" }.sumOf { it.group.users })
        assertEquals(0, report.segments.filter { it.value == null }.sumOf { it.group.users })
        val original = unconverted!!
        val repeated = original.copy(eventId = UUID.randomUUID().toString(), timestamp = start.plusSeconds(10).toString(),
            analysis = ExposureAnalysisContext(mapOf("device" to "desktop"), 999.0, original.analysis!!.baselineMeasuredAt))
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(repeated)).results.single().status)
        assertEquals(report.groups, analytics.report(experiment.id!!).groups)
        verifyPage(experiment.id!!)
        val late = original.copy(eventId = UUID.randomUUID().toString(), type = "conversion", timestamp = start.plusSeconds(60).toString(),
            eventName = "purchase", exposureEventId = original.eventId, analysis = null)
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(late)).results.single().status)
        val blocked = analytics.report(experiment.id!!)
        assertFalse(blocked.available)
        assertEquals(1, blocked.invalidUsers)
        assertNull(blocked.comparisons.single().sequential)
        assertNull(blocked.comparisons.single().bayesian)
    }

    @Test fun `plan creation is limited to unstarted experiments with valid predefined cohorts`() {
        val experiment = create()
        assertThrows(IllegalArgumentException::class.java) { planService.create(experiment.id!!, AnalysisPlanInput("missing")) }
        assertThrows(IllegalArgumentException::class.java) { planService.create(experiment.id!!, AnalysisPlanInput("A", outcomeHours = 0)) }
        assertThrows(IllegalArgumentException::class.java) { planService.create(experiment.id!!, AnalysisPlanInput("A", cupedEnabled = true)) }
        experimentService.startExperiment(experiment.id!!)
        assertThrows(IllegalArgumentException::class.java) { planService.create(experiment.id!!, AnalysisPlanInput("A")) }
        assertEquals(0, plans.count())
    }

    @Test fun `analysis plan form validates timestamps and locks the persisted design over HTTP`() {
        val experiment = create()
        withAdmin { http, url ->
            fun form() = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/${experiment.id}/analysis")).GET().build(), HttpResponse.BodyHandlers.ofString())
            val page = form()
            assertEquals(200, page.statusCode())
            val token = Regex("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").find(page.body())!!.groupValues[1]
            var responseBody = ""
            fun post(values: Map<String, String>): Int {
                val payload = (values + ("_csrf" to token)).entries.joinToString("&") {
                    URLEncoder.encode(it.key, Charsets.UTF_8) + "=" + URLEncoder.encode(it.value, Charsets.UTF_8)
                }
                val response = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/${experiment.id}/analysis/plan"))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString())
                responseBody = response.body()
                return response.statusCode()
            }
            val fields = mapOf("controlVariant" to "A", "outcomeHours" to "24", "latenessHours" to "24", "segments" to "device=mobile,desktop")
            assertEquals(400, post(fields + ("baselineCutoff" to "not-a-date")))
            assertTrue(responseBody.contains("사전 데이터 마감 시각은 UTC 날짜·시간 형식이어야 합니다."), responseBody)
            assertEquals(400, post(fields + ("outcomeHours" to "0")))
            assertTrue(responseBody.contains("관측 기간은 1–720시간"), responseBody)
            assertFalse(plans.existsById(experiment.id!!))
            assertEquals(302, post(fields))
            assertTrue(experiments.findById(experiment.id!!).orElseThrow().configurationLocked)
            assertEquals(400, post(fields))
            assertEquals(200, form().statusCode())
        }
    }

    @Test fun `sample calculator preserves inputs previews without saving then locks the design`() {
        val id = create().id!!
        withAdmin { http, url ->
            val path = "$url/admin/experiments/$id/analysis"
            fun get(uri: String) = http.send(HttpRequest.newBuilder(URI.create(uri)).GET().build(), HttpResponse.BodyHandlers.ofString())
            val token = Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(get(path).body())!!.groupValues[1]
            val fields = mapOf("_csrf" to token, "controlVariant" to "A", "outcomeHours" to "24", "latenessHours" to "12",
                "segments" to "device=mobile", "sampleDesignEnabled" to "true", "hypothesis" to "구매 흐름 개선",
                "baselinePercent" to "10", "effectPoints" to "1", "powerPercent" to "80",
                "dailyUsers" to "1000", "minimumDays" to "7")
            fun post(inputs: Map<String, String>): HttpResponse<String> {
                val payload = inputs.entries.joinToString("&") {
                    URLEncoder.encode(it.key, Charsets.UTF_8) + "=" + URLEncoder.encode(it.value, Charsets.UTF_8)
                }
                return http.send(HttpRequest.newBuilder(URI.create("$path/plan"))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString())
            }
            val invalidPreview = post(fields + mapOf("preview" to "true", "effectPoints" to "0"))
            assertEquals(400, invalidPreview.statusCode(), invalidPreview.body())
            assertTrue(invalidPreview.body().contains("MDE는 0일 수 없습니다"))
            assertTrue(invalidPreview.body().contains("구매 흐름 개선"))
            val preview = post(fields + ("preview" to "true"))
            assertEquals(200, preview.statusCode(), preview.body())
            assertTrue(preview.body().contains("14,751"), preview.body())
            assertTrue(preview.body().contains("device=mobile"), preview.body())
            assertFalse(plans.existsById(id))
            assertFalse(experimentService.isConfigurationLocked(id))
            assertEquals(302, post(fields).statusCode())
            assertTrue(experimentService.isConfigurationLocked(id))
            assertEquals("구매 흐름 개선", sampleProgress.get(id)!!.design.hypothesis)
            assertEquals(setOf(14751L), sampleProgress.get(id)!!.design.targets.values.toSet())
            for (page in listOf(path, path.removeSuffix("/analysis"))) {
                val response = get(page)
                assertEquals(200, response.statusCode(), response.body())
                assertTrue(response.body().contains("0 / 14,751"), response.body())
            }
        }
    }

    @Test fun `sample readiness uses each finalized cohort and the recorded termination time`() {
        val id = create().id!!
        val plan = planService.create(id, AnalysisPlanInput("A", 1, 0,
            sampleDesign = SampleDesignInput("전환율이 개선된다", 35.0, 45.0, 80, 30, 2)))
        val start = plan.createdAt.withNano(0).plusSeconds(2)
        val target = sampleProgress.get(id)!!.design.targets.getValue("A").toInt()
        experimentService.startExperiment(id)
        fun expose(variant: String, count: Int) {
            val events = List(count) { index ->
                val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "$variant-$index", "advanced", variant,
                    start.toInstant(ZoneOffset.UTC).toString(), "a".repeat(64))
                if (index % 2 == 0) listOf(exposure, exposure.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
                    eventName = "purchase", exposureEventId = exposure.eventId,
                    timestamp = start.plusMinutes(1).toInstant(ZoneOffset.UTC).toString())) else listOf(exposure)
            }.flatten()
            assertTrue(ingestion.ingest(events).results.all { it.status == EventStatus.ACCEPTED })
        }
        expose("A", target)
        assertEquals(target, finalizer.finalizeDue(start.plusHours(1)))
        expose("B", target)
        val waiting = sampleProgress.get(id, start.plusDays(2))!!
        assertTrue(waiting.rows.first { it.variant == "A" }.reached)
        assertEquals(target.toLong(), waiting.rows.first { it.variant == "B" }.pending)
        assertFalse(waiting.targetsReached)
        assertTrue(waiting.minimumDaysReached)
        assertEquals(target, finalizer.finalizeDue(start.plusHours(1)))
        assertTrue(sampleProgress.get(id, start.plusDays(2))!!.targetsReached)
        assertEquals(ComparisonStatus.NOT_ENDED, sampleProgress.get(id, start.plusDays(2))!!.comparison.status)

        experiments.save(experiments.findById(id).orElseThrow().apply { status = ExperimentStatus.ENDED })
        fun end(at: LocalDateTime) = changes.save(ExperimentChangeEntity(experimentId = id, experimentKey = "advanced",
            action = "UPDATE", beforeSnapshot = """{"status":"ACTIVE"}""", afterSnapshot = """{"status":"ENDED"}""", changedAt = at, actor = "test"))
        val early = end(start.plusDays(1))
        val stopped = sampleProgress.get(id, start.plusDays(3))!!
        assertFalse(stopped.minimumDaysReached)
        assertNull(stopped.comparison.pValue)
        changes.delete(early)
        end(start.plusDays(2))
        val ready = sampleProgress.get(id, start.plusDays(3))!!
        assertTrue(ready.minimumDaysReached)
        assertEquals(ComparisonStatus.AVAILABLE, ready.comparison.status, ready.comparison.message)
        assertEquals(1.0, ready.comparison.pValue!!, 1e-9)

        observations.save(observations.findAll().first().apply { invalidReason = "LATE_CONVERSION_AFTER_FINALIZATION" })
        val invalid = sampleProgress.get(id, start.plusDays(3))!!
        assertEquals((target * 2 - 1).toLong(), invalid.rows.sumOf { it.completed })
        assertNull(invalid.comparison.pValue)
    }

    @Test fun `first exposure controls metadata and window while invalid baselines and late earlier exposures remain visible`() {
        val experiment = create()
        val cutoff = LocalDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0)
        planService.create(experiment.id!!, AnalysisPlanInput("A", 1, 1, mapOf("device" to listOf("mobile")),
            true, cutoff, "previous week purchases"))
        experimentService.startExperiment(experiment.id!!)
        val start = Instant.now().plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        fun send(event: ClientEvent) = assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(event)).results.single().status)
        fun exposure(user: String, offset: Long, context: ExposureAnalysisContext? = null) = ClientEvent(
            UUID.randomUUID().toString(), "exposure", user, "advanced", "A", start.plusSeconds(offset).toString(), "a".repeat(64), analysis = context)
        val first = exposure("reordered", 10, ExposureAnalysisContext(mapOf("device" to "unregistered"), 9.0,
            cutoff.plusHours(1).toInstant(ZoneOffset.UTC).toString()))
        send(first)
        assertNull(observations.findAll().single().baselineValue)
        assertEquals("{}", observations.findAll().single().segmentsJson)
        send(exposure("reordered", 0, ExposureAnalysisContext(mapOf("device" to "mobile"), 0.0,
            cutoff.toInstant(ZoneOffset.UTC).toString())))
        assertEquals(0.0, observations.findAll().single().baselineValue)
        assertEquals(LocalDateTime.ofInstant(start, ZoneOffset.UTC), observations.findAll().single().exposedAt)
        // Exactly the end is excluded, even when received before finalization.
        send(first.copy(eventId = UUID.randomUUID().toString(), type = "conversion", timestamp = start.plusSeconds(3600).toString(),
            eventName = "purchase", exposureEventId = first.eventId, analysis = null))
        val multiple = exposure("multiple", 0)
        send(multiple)
        send(multiple.copy(eventId = UUID.randomUUID().toString(), variant = "B"))
        assertEquals("MULTIPLE_VARIANTS", observations.findAll().single { it.userId == "multiple" }.invalidReason)
        assertEquals(2, finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(7200), ZoneOffset.UTC)))
        assertEquals("MULTIPLE_VARIANTS", observations.findAll().single { it.userId == "multiple" }.invalidReason)
        assertEquals(0L, observations.findAll().single { it.userId == "reordered" }.outcomeValue)
        send(first.copy(eventId = UUID.randomUUID().toString(), type = "conversion", timestamp = start.plusSeconds(3601).toString(),
            eventName = "purchase", exposureEventId = first.eventId, analysis = null))
        assertNull(observations.findAll().single { it.userId == "reordered" }.invalidReason)
        send(exposure("reordered", -1))
        assertEquals("LATE_EARLIER_EXPOSURE", observations.findAll().single { it.userId == "reordered" }.invalidReason)
    }

    private fun verifyPage(id: Long) = withAdmin { http, url ->
        val response = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/$id/analysis")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        listOf("Sequential testing", "Bayesian 분석", "CUPED", "세그먼트별 분석", "mobile").forEach { assertTrue(response.body().contains(it)) }
    }

    private fun withAdmin(block: (HttpClient, String) -> Unit) {
        val url = "http://localhost:${environment.getProperty("local.server.port")}/prism"
        HttpClient.newBuilder().cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ALL)).build().use { http ->
            val page = http.send(HttpRequest.newBuilder(URI.create("$url/login")).GET().build(), HttpResponse.BodyHandlers.ofString())
            val token = Regex("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").find(page.body())!!.groupValues[1]
            val login = "username=admin&password=prism-test-password&_csrf=" + URLEncoder.encode(token, Charsets.UTF_8)
            assertEquals(302, http.send(HttpRequest.newBuilder(URI.create("$url/login")).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(login)).build(), HttpResponse.BodyHandlers.ofString()).statusCode())
            block(http, url)
        }
    }
}
