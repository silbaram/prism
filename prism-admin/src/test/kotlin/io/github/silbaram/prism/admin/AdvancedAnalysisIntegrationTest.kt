package io.github.silbaram.prism.admin

import io.github.silbaram.prism.infrastructure.analysis.ObservationFinalizationStore
import io.github.silbaram.prism.admin.service.*
import io.github.silbaram.prism.admin.service.dto.*
import io.github.silbaram.prism.api.event.DirectConversionWriter
import io.github.silbaram.prism.api.event.DirectExposureWriter
import io.github.silbaram.prism.api.event.LedgerWorker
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
@Import(LedgerWorker::class, EventIngestionService::class, DirectExposureWriter::class, DirectConversionWriter::class, PipelineConfiguration::class)
class AdvancedAnalysisIntegrationTest {
    @Autowired lateinit var experiments: ExperimentRepository
    @Autowired lateinit var experimentService: ExperimentService
    @Autowired lateinit var sampleProgress: SampleProgressService
    @Autowired lateinit var evidenceReader: ResultEvidenceReader
    @Autowired lateinit var explanations: ResultExplanationService
    @Autowired lateinit var reviews: ReleaseReviewService
    @Autowired lateinit var plans: AnalysisPlanRepository
    @Autowired lateinit var planService: AnalysisPlanService
    @Autowired lateinit var observations: AnalysisObservationRepository
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean lateinit var snapshotReader: AnalysisSnapshotReader
    @Autowired lateinit var analytics: AdvancedAnalysisService
    @Autowired lateinit var business: BusinessMetricsService
    @Autowired lateinit var store: ObservationFinalizationStore
    @Autowired lateinit var finalizer: AnalysisFinalizer
    @Autowired lateinit var ledger: OrderLedgerService
    @Autowired lateinit var worker: LedgerWorker
    @Autowired lateinit var quality: DataQualityService
    @Autowired lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate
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
        jdbc.update("DELETE FROM attribution_failures")
        jdbc.update("DELETE FROM revenue_refund")
        observations.deleteAll(); plans.deleteAll(); conversions.deleteAll(); impressions.deleteAll()
        receipts.deleteAll(); experiments.deleteAll(); changes.deleteAll()
    }
    @Test
    fun `quality counts distinct failed payloads until a matching retry succeeds or the window expires`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val users = cohort(Instant.now().minusSeconds(10))
        val missing = goal(users.first(), 1)
        val wrong = goal(users[1], 1).copy(variant = "B")
        ingest(users.drop(1))
        fun report(state: PipelineObservationState = PipelineObservationState.NOT_CONFIGURED) =
            quality.inspect(experimentService.getExperimentWithVariants(id), LocalDateTime.now(ZoneOffset.UTC),
                PipelineObservation(state, null, null))
        repeat(2) {
            assertEquals(listOf(EventStatus.RETRY, EventStatus.REJECTED),
                ingestion.ingest(listOf(missing, wrong)).results.map { it.status })
        }
        val failed = report().rows.associateBy { it.variant }
        assertEquals(1L, failed.getValue("A").missing)
        assertEquals(1L, failed.getValue("B").conflicts)
        ingest(listOf(users.first(), missing))
        val retried = report()
        assertEquals(0L, retried.rows.sumOf { it.missing })
        assertEquals(1L, retried.rows.sumOf { it.conflicts })
        assertFalse(retried.canExpand)
        jdbc.update("UPDATE attribution_failures SET detected_at=?", java.sql.Timestamp.from(Instant.now().minusSeconds(1000)))
        assertTrue(report().canExpand)
        assertFalse(report(PipelineObservationState.UNAVAILABLE).canExpand)
    }

    private fun csv(vararg events: ClientEvent): ByteArray {
        val lines = events.map {
            val money = Revenue.parse(it)!!
            listOf(it.eventId, it.exposureEventId, it.timestamp, money.amountMinor, money.currency,
                money.itemCount, money.purchaseEventId).joinToString(",") { value -> value?.toString().orEmpty() }
        }
        return (OrderLedgerCsv.HEADER + "\r\n" + lines.joinToString("\r\n") + "\r\n").toByteArray()
    }

    @Test fun `ledger compares the stored order then fills missing transactions exactly once despite late exposure and refund`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val start = Instant.now().minusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        val a = goal(users.first(), 10, Revenue(50000, "KRW", itemCount = 3))
        val refund = goal(users.first(), 30, Revenue(10000, "KRW", a.eventId))
        val b = goal(users.last(), 20, Revenue(3250, "USD"))
        val reversal = goal(users.last(), 25, Revenue(3250, "USD", b.eventId))
        ingest(users.dropLast(1) + a)
        val input = csv(reversal, b, refund, a)
        val batch = ledger.preview(id, input, "operator")
        fun report() = ledger.report(id, batch)
        assertEquals(batch, ledger.preview(id, input, "operator"))
        assertEquals(1, report().matched)
        assertEquals(2, report().issues.count { it.reason == "노출 대기" })
        assertEquals(1, conversions.count())
        assertThrows(IllegalArgumentException::class.java) { ledger.request(id + 1, batch, "operator") }
        assertThrows(IllegalArgumentException::class.java) { ledger.report(id + 1, batch) }
        withAdmin { http, url ->
            val path = "$url/admin/experiments/$id/ledger?batch=$batch"
            val page = http.send(HttpRequest.newBuilder(URI.create(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, page.statusCode(), page.body().take(300))
            assertTrue("누락 거래 반영 요청" in page.body())
            assertFalse(page.body().contains(a.eventId) || page.body().contains(a.userId))
        }
        ledger.request(id, batch, "operator")
        ledger.request(id, batch, "operator")
        val now = Instant.now().plusSeconds(2)
        worker.process(now)
        assertEquals(2, report().pending)
        assertEquals(2, report().matched)
        ingest(listOf(users.last()))
        worker.process(now.plusSeconds(20))
        assertEquals(1, report().pending)
        Executors.newFixedThreadPool(2).use { pool ->
            List(2) { pool.submit { worker.process(now.plusSeconds(60)) } }.forEach { it.get(10, TimeUnit.SECONDS) }
        }
        val result = report()
        assertEquals(4, result.matched)
        assertTrue(result.issues.isEmpty())
        assertTrue(result.totals.all { it.expected == it.recorded })
        assertEquals("40000", result.totals.single { it.variant == "A" }.recorded.toPlainString())
        assertEquals("0.00", result.totals.single { it.variant == "B" }.recorded.toPlainString())
        val metrics = business.report(id, null).revenue
        assertEquals("40000", metrics.single { it.variant == "A" && it.currency == "KRW" }.net.toPlainString())
        assertEquals(0L, metrics.single { it.variant == "B" && it.currency == "USD" }.orders)
        val reordered = ledger.preview(id, csv(a, b, refund, reversal), "operator")
        ledger.request(id, reordered, "operator")
        worker.process()
        assertEquals(2L, conversions.count())
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM revenue_refund", Int::class.java))
        assertEquals(4, ledger.report(id, reordered).matched)
    }

    @Test fun `ledger blocks conflicts and never accepts private columns or invalid money`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val user = cohort(Instant.now().minusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).first()
        val order = goal(user, 1, Revenue(1000, "USD"))
        ingest(listOf(user, order))
        val text = csv(order).decodeToString()
        for (bad in listOf(text.replace("event_id,", "email,event_id,"),
            text.replace(order.eventId, "private@example.org"), text.replace(",1000,USD,", ",-1,USD,"),
            text.replace("USD", "ZZZ"), text.replace("Z,", ".0000000Z,"), csv(order, order).decodeToString(),
            csv(order, goal(user, 2, Revenue(1001, "USD", order.eventId))).decodeToString())) {
            val error = assertThrows(IllegalArgumentException::class.java) { ledger.preview(id, bad.toByteArray(), "writer") }
            assertFalse(error.message.orEmpty().contains("private@"))
        }
        assertTrue(ledger.history(id).isEmpty())
        val mismatch = ledger.preview(id, text.replace(",1000,USD,", ",2000,USD,").toByteArray(), "writer")
        val report = ledger.report(id, mismatch)
        assertEquals(1, report.blocked)
        assertEquals("-10.00", report.totals.single().difference.toPlainString())
        assertThrows(IllegalArgumentException::class.java) { ledger.request(id, mismatch, "writer") }
        val another = experimentService.createExperiment(ExperimentCreateDto("other-ledger", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50)))).id!!
        experimentService.startExperiment(another)
        val foreign = ledger.preview(another, csv(order), "writer")
        assertEquals(1, ledger.report(another, foreign).blocked)
        assertNull(ledger.report(another, foreign).totals.single().variant)
        assertThrows(IllegalArgumentException::class.java) { ledger.request(another, foreign, "writer") }
        assertEquals(1L, conversions.count())
    }

    @Test fun `ledger protects a refund if a conflicting order arrives after confirmation`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val user = cohort(Instant.now().minusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).first()
        val order = goal(user, 1, Revenue(1000, "USD"))
        val refund = goal(user, 2, Revenue(500, "USD", order.eventId))
        ingest(listOf(user))
        val batch = ledger.preview(id, csv(order, refund), "writer")
        ledger.request(id, batch, "writer")
        ingest(listOf(goal(user, 1, Revenue(2000, "USD")).copy(eventId = order.eventId)))
        // Simulate the order and refund being claimed on different pages.
        jdbc.update("UPDATE ledger_entries SET retry_at=? WHERE event_id=?",
            java.sql.Timestamp.from(Instant.now().plusSeconds(120)), order.eventId)
        worker.process(Instant.now().plusSeconds(1))
        assertEquals(2, ledger.report(id, batch).blocked)
        assertEquals(0L, conversions.findAll().single().refundedMinor)
    }

    @Test fun `ledger expires a missing purchase and permits explicit replay when it arrives`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val user = cohort(Instant.now().minusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).first()
        val order = goal(user, 1, Revenue(1000, "USD"))
        val refund = goal(user, 2, Revenue(900, "USD", order.eventId))
        ingest(listOf(user))
        val batch = ledger.preview(id, csv(refund), "writer")
        fun delayed() = quality.inspect(experimentService.getExperimentWithVariants(id),
            LocalDateTime.now(ZoneOffset.UTC).plusMinutes(6), PipelineObservation(PipelineObservationState.NOT_CONFIGURED, null, null))
        assertFalse(delayed().ledgerDelayed)
        ledger.request(id, batch, "writer")
        assertTrue(delayed().issues.any { "원장" in it })
        assertFalse(delayed().canExpand)
        worker.process(Instant.now().plus(Duration.ofDays(8)))
        assertFalse(delayed().ledgerDelayed)
        assertTrue("만료" in ledger.report(id, batch).issues.single().action)
        ingest(listOf(order))
        ledger.request(id, batch, "writer")
        worker.process(Instant.now().plusSeconds(2))
        assertEquals(1, ledger.report(id, batch).matched)
        assertEquals(900L, conversions.findAll().single().refundedMinor)
        val partials = csv(goal(user, 3, Revenue(60, "USD", order.eventId)),
            goal(user, 4, Revenue(50, "USD", order.eventId)))
        val extra = ledger.preview(id, partials, "writer")
        assertEquals(2, ledger.report(id, extra).blocked)
        assertThrows(IllegalArgumentException::class.java) { ledger.request(id, extra, "writer") }
    }

    @Test fun `ledger blocks missing quantities and foreign currencies before recording a planned order`() {
        val id = create().id!!
        val metric = CustomMetric("상품 수", MetricNumerator.ITEMS, MetricDenominator.USERS)
        planService.create(id, AnalysisPlanInput("A", 1, 0, primaryMetric = PrimaryMetric.CUSTOM,
            revenueCurrency = "USD", customMetric = metric))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        val missing = goal(users.first(), 0, Revenue(1200, "USD"))
        val foreign = goal(users.last(), 0, Revenue(50000, "KRW", itemCount = 3))
        val batch = ledger.preview(id, csv(missing, foreign), "owner")
        val report = ledger.report(id, batch)
        assertFalse(report.canRequest)
        assertEquals(listOf("필수 상품 수 누락", "분석 계획 통화 불일치"), report.issues.map { it.reason })
        ingest(users)
        assertThrows(IllegalArgumentException::class.java) { ledger.request(id, batch, "owner") }
        assertEquals(0L, conversions.count())
        val valid = goal(users.first(), 0, Revenue(1200, "USD", itemCount = 2)).copy(eventId = missing.eventId)
        val refund = goal(users.first(), 0, Revenue(200, "USD", valid.eventId))
        val corrected = ledger.preview(id, csv(valid, refund), "owner")
        ledger.request(id, corrected, "owner")
        worker.process(start.plusSeconds(2))
        worker.process(start.plusSeconds(10))
        assertEquals(2, ledger.report(id, corrected).matched)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3601), ZoneOffset.UTC))
        assertEquals(0L, analytics.report(id).invalidUsers)
    }

    @Test fun `ledger worker rechecks planned currency and never materializes an incompatible row`() {
        val id = create().id!!
        planService.create(id, AnalysisPlanInput("A", primaryMetric = PrimaryMetric.NET_REVENUE_PER_USER,
            revenueCurrency = "KRW"))
        experimentService.startExperiment(id)
        val user = cohort(Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).first()
        ingest(listOf(user))
        val batch = ledger.preview(id, csv(goal(user, 1, Revenue(1200, "USD"))), "owner")
        assertFalse(ledger.report(id, batch).canRequest)
        assertThrows(IllegalArgumentException::class.java) { ledger.request(id, batch, "owner") }
        val now = java.sql.Timestamp.from(Instant.now())
        jdbc.update("UPDATE ledger_batches SET requested_at = ? WHERE id = ?", now, batch)
        jdbc.update("UPDATE ledger_entries SET state = 'PENDING', retry_at = ? WHERE batch_id = ?", now, batch)
        worker.process(Instant.now().plusSeconds(1))
        assertEquals("REJECTED", jdbc.queryForObject("SELECT state FROM ledger_entries WHERE batch_id = ?", String::class.java, batch))
        assertEquals(0L, conversions.count())
    }

    @Test fun `only confirmed outstanding transactions block adoption and appear on the analysis screen`() {
        val id = create().id!!
        val metric = CustomMetric("빈도", MetricNumerator.EVENTS, MetricDenominator.USERS)
        planService.create(id, AnalysisPlanInput("A", 1, 0, primaryMetric = PrimaryMetric.CUSTOM, customMetric = metric))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        ingest(users + listOf(goal(users[0], 0), goal(users[10], 0), goal(users[11], 0)))
        val batch = ledger.preview(id, csv(goal(users[1], 0, Revenue(1200, "USD"))), "owner")
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3601), ZoneOffset.UTC))
        assertTrue("B" in reviews.review(ended).eligible)
        ledger.request(id, batch, "owner")
        val pending = reviews.review(ended)
        assertTrue(pending.eligible.isEmpty())
        assertTrue(pending.issues.any { "원장 1건" in it })
        assertThrows(IllegalArgumentException::class.java) { pending.approve("B", "override") }
        withAdmin { http, url ->
            val request = HttpRequest.newBuilder(URI.create("$url/admin/experiments/$id/analysis")).GET().build()
            val page = http.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, page.statusCode())
            assertTrue("원장 1건 반영 대기" in page.body())
        }
        worker.process(start.plusSeconds(3605))
        val complete = reviews.review(ended)
        assertFalse(complete.issues.any { "원장" in it })
        assertTrue(complete.eligible.isEmpty())
        assertEquals(1L, analytics.report(id).invalidUsers)
    }

    @Test fun `SDK replays of ledger purchases and refunds use instant equality and reject changed fields`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val user = cohort(Instant.now().minusSeconds(55).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).first()
        ingest(listOf(user))
        val order = goal(user, 1, Revenue(1000, "USD"))
        val refund = goal(user, 2, Revenue(100, "USD", order.eventId))
        val batch = ledger.preview(id, csv(order, refund), "owner")
        ledger.request(id, batch, "owner")
        worker.process(Instant.now().plusSeconds(1))
        worker.process(Instant.now().plusSeconds(10))
        for (event in listOf(order, refund)) {
            fun status(time: String) = ingestion.ingest(listOf(event.copy(timestamp = time))).results.single().status
            assertEquals(EventStatus.DUPLICATE, status(event.timestamp.replace("Z", ".000Z")))
            assertEquals(EventStatus.DUPLICATE, status(event.timestamp.replace("Z", ".000000Z")))
            assertEquals(EventStatus.REJECTED, status(event.timestamp.replace("Z", ".000001Z")))
        }
        val changed = order.copy(extensions = mapOf(Revenue.FIELD to Revenue(1001, "USD").metadata()))
        assertEquals(EventStatus.REJECTED, ingestion.ingest(listOf(changed)).results.single().status)
        assertEquals(2, ledger.report(id, batch).matched)
        assertEquals(100L, conversions.findAll().single().refundedMinor)
    }

    @Test fun `late SDK receipts clear quality and release gates before the next ledger retry`() {
        val id = create().id!!
        experimentService.startExperiment(id)
        val user = cohort(Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).first()
        val event = goal(user, 5, Revenue(1000, "USD"))
        val batch = ledger.preview(id, csv(event), "owner")
        ledger.request(id, batch, "owner")
        val now = Instant.now().plusSeconds(2)
        listOf(0L, 6L, 17L, 38L, 79L, 160L).forEach { worker.process(now.plusSeconds(it)) }
        val exp = experimentService.getExperimentWithVariants(id)
        fun delayed() = quality.inspect(exp, LocalDateTime.ofInstant(now.plusSeconds(305), ZoneOffset.UTC),
            PipelineObservation(PipelineObservationState.NOT_CONFIGURED, null, null)).ledgerDelayed
        assertTrue(delayed())
        assertTrue(reviews.review(exp).issues.any { "원장" in it })
        ingest(listOf(user, event))
        assertEquals(0, ledger.report(id, batch).pending)
        assertFalse(delayed())
        assertFalse(reviews.review(exp).issues.any { "원장" in it })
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

    @Test fun `explanation uses only completed planned conversions and holds on late collection`() {
        val id = create().id!!
        planService.create(id, AnalysisPlanInput("A", 1, 0))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        ingest(users + users.filterIndexed { index, _ -> index % 2 == 0 }.map { goal(it, 0) })
        fun report() = explanations.explain(evidenceReader.read(id))
        val waiting = report()
        assertFalse(waiting.ready)
        assertTrue(waiting.observations.all { it.users == 0L && it.value == null })
        assertTrue("20명" in waiting.reason, waiting.toString())
        experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3601), ZoneOffset.UTC))
        val done = report()
        assertEquals(1.0, done.pValue, done.toString())
        assertTrue(done.observations.all { it.users == 10L && it.converted == 5L && it.value == 50.0 })
        jdbc.update("UPDATE log_conversion SET timestamp=?", java.sql.Timestamp.from(start.minusSeconds(10000)))
        val held = report()
        assertFalse(held.ready)
        assertNull(held.pValue)
        assertTrue("수집 지연" in held.reason, held.toString())
    }

    @Test fun `detail and explanation use the same planned conversion window without a fixed sample design`() {
        val id = create().id!!
        planService.create(id, AnalysisPlanInput("A", 1, 2))
        experimentService.startExperiment(id)
        // Simulate four elapsed hours. Both groups converted at 50% within the first hour.
        val start = Instant.now().minusSeconds(14400).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        jdbc.update("UPDATE analysis_plans SET created_at=? WHERE experiment_id=?",
            java.sql.Timestamp.from(start.minusSeconds(1)), id)
        val users = cohort(start) + cohort(start).map { it.copy(userId = "second-" + it.userId) }
        ingest(users + users.filterIndexed { index, _ -> index % 2 == 0 }.map { goal(it, 0) } +
            users.filterIndexed { index, user -> user.variant == "B" && index % 2 == 1 }.map { goal(it, 3700) })
        jdbc.update("UPDATE log_impression SET received_at=timestamp WHERE experiment_key='advanced'")
        jdbc.update("UPDATE log_conversion SET received_at=timestamp WHERE experiment_key='advanced'")
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        val waiting = evidenceReader.detail(ended)
        assertTrue(waiting.raw.comparison.pValue!! < 0.05)
        assertNull(waiting.primary.comparison.pValue)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(11000), ZoneOffset.UTC))
        val result = explanations.explain(evidenceReader.read(id))
        assertEquals(1.0, result.pValue)
        assertTrue(result.observations.all { it.value == 50.0 })
        assertEquals(result.pValue, reviews.review(ended).comparison?.pValue)
        withAdmin { http, url ->
            val page = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/$id")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body()
            assertTrue("전체 기간 요약 · 참고용" in page)
            val test = page.substringAfter("id=\"experiment-test\"").substringBefore("</section>")
            assertTrue("p = 1.0" in test && "카이제곱 = 0.0000" in test, test)
            assertFalse("p = ${waiting.raw.comparison.pValue}" in test)
        }
    }

    @Test fun `custom explanation shows the completed ratio and difference interval without conversion inference`() {
        val id = create().id!!
        val metric = CustomMetric("객단가", MetricNumerator.NET_REVENUE, MetricDenominator.VALID_ORDERS)
        planService.create(id, AnalysisPlanInput("A", 1, 0, primaryMetric = PrimaryMetric.CUSTOM,
            revenueCurrency = "USD", customMetric = metric))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        fun buy(n: Int, amount: Long) = goal(users[n], 0, Revenue(amount, "USD"))
        ingest(users + listOf(buy(0, 1000), buy(1, 3000), buy(10, 2000), buy(11, 4000)))
        experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3601), ZoneOffset.UTC))
        val report = explanations.explain(evidenceReader.read(id))
        assertTrue(report.ready, report.toString())
        assertEquals("객단가", report.metricLabel)
        assertEquals("USD/주문", report.unit)
        assertNull(report.pValue)
        val b = report.observations.single { it.variant == "B" }
        assertEquals(30.0, b.value)
        assertEquals(10.0, b.difference)
        assertNotNull(b.interval)
        assertTrue("1개가 0을 포함" in report.reason)
        withAdmin { http, url ->
            val path = "$url/admin/experiments/$id"
            fun detail() = http.send(HttpRequest.newBuilder(URI.create(path)).GET().build(), HttpResponse.BodyHandlers.ofString()).body()
            val token = Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(detail())!!.groupValues[1]
            val response = http.send(HttpRequest.newBuilder(URI.create("$path/explanation"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("_csrf=" + URLEncoder.encode(token, Charsets.UTF_8))).build(),
                HttpResponse.BodyHandlers.ofString())
            assertEquals(302, response.statusCode())
            val html = detail().substringAfter("data-explanation-ready").substringBefore("</section>")
            assertTrue("차이의 95% 신뢰구간" in html && "0 포함" in html && "분자 합계" in html)
            assertFalse("#experiment-test" in html)
        }
    }

    @Test fun `custom order value uses the ratio of totals and user clustered uncertainty through adoption`() {
        val id = create().id!!
        withAdmin { http, url ->
            val path = "$url/admin/experiments/$id/analysis"
            val form = http.send(HttpRequest.newBuilder(URI.create(path)).GET().build(), HttpResponse.BodyHandlers.ofString()).body()
            assertTrue("metric-builder" in form)
            val token = Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(form)!!.groupValues[1]
            val fields = "_csrf=" + URLEncoder.encode(token, Charsets.UTF_8) +
                "&controlVariant=A&outcomeHours=168&latenessHours=1&primaryMetric=CUSTOM&metricName=Basket" +
                "&numerator=NET_REVENUE&denominator=VALID_ORDERS"
            fun save(extra: String) = http.send(HttpRequest.newBuilder(URI.create("$path/plan"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(fields + extra)).build(), HttpResponse.BodyHandlers.ofString()).statusCode()
            assertEquals(400, save(""))
            assertEquals(302, save("&revenueCurrency=usd"))
            assertEquals(400, save("&revenueCurrency=KRW"))
        }
        val plan = plans.findById(id).orElseThrow()
        assertEquals("Basket", plan.metricLabel)
        assertEquals(1, plan.customMetric!!.version)
        assertEquals("USD/주문", plan.displayUnit)
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        fun buy(n: Int, amount: Long) = goal(users[n], 1, Revenue(amount, "USD"))
        val first = buy(0, 2000)
        val cancelled = buy(2, 9000)
        ingest(users + listOf(first, buy(0, 2000), buy(1, 3000), cancelled, buy(10, 6000), buy(11, 3000),
            goal(users[0], 2, Revenue(400, "USD", first.eventId)),
            goal(users[0], 3, Revenue(600, "USD", first.eventId)),
            goal(users[2], 4, Revenue(9000, "USD", cancelled.eventId)),
            goal(users[0], 169 * 3600L, Revenue(100, "USD", first.eventId)),
            goal(users[1], 168 * 3600L, Revenue(9999, "USD"))))
        assertEquals(EventStatus.DUPLICATE, ingestion.ingest(listOf(first)).results.single().status)
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        assertEquals(20, finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(169 * 3600L), ZoneOffset.UTC)))
        val (a, b) = analytics.report(id).metricResults
        assertEquals(10L, a.users)
        assertEquals(20.0, a.mean)
        assertEquals(45.0, b.mean)
        val supplemental = business.report(id, null, start.plusSeconds(169 * 3600L - 1)).revenue.associateBy { it.variant }
        assertEquals(a.mean, supplemental.getValue("A").aov!!.toDouble())
        assertEquals(b.mean, supplemental.getValue("B").aov!!.toDouble())
        // SciPy t.interval applied to (X - ratio * Y) / mean(Y), with 8 non-buyers per arm.
        assertEquals(-1.55732852534404, b.interval!!.lower, 1e-7)
        assertEquals(51.55732852534404, b.interval!!.upper, 1e-7)
        val review = reviews.review(ended)
        assertEquals(25.0, review.rows.last().difference)
        assertTrue("Basket" in review.adoptionSummary("B"))
        assertTrue("B" in review.eligible)
        withAdmin { http, url ->
            for (suffix in listOf("", "/analysis")) {
                val page = http.send(HttpRequest.newBuilder(URI.create("$url/admin/experiments/$id$suffix")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                assertEquals(200, page.statusCode())
                assertTrue("Basket" in page.body() && "USD/주문" in page.body() && "45.000" in page.body())
            }
        }
        ingest(listOf(goal(users[0], 5, Revenue(500, "USD", first.eventId))))
        assertEquals(1, analytics.report(id).invalidUsers)
        assertTrue(reviews.review(ended).eligible.isEmpty())
    }

    @ParameterizedTest @ValueSource(strings = ["USERS", "ACTIVE_USERS"])
    fun `custom event frequency uses selected population and counts repeat actions`(basis: String) {
        val id = create().id!!
        val metric = CustomMetric("반복 횟수", MetricNumerator.EVENTS, MetricDenominator.valueOf(basis))
        planService.create(id, AnalysisPlanInput("A", 1, 0, primaryMetric = PrimaryMetric.CUSTOM, customMetric = metric))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        ingest(users + listOf(goal(users[0], 5), goal(users[0], 10), goal(users[1], 5), goal(users[1], 3600)))
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3600), ZoneOffset.UTC))
        val report = analytics.report(id)
        assertEquals(0L, report.invalidUsers)
        val (a, b) = report.metricResults
        assertEquals(3, a.numerator!!.intValueExact())
        if (basis == "USERS") {
            assertEquals(0.3, a.mean)
            assertEquals(0.0, b.mean)
            assertNotNull(b.interval)
        } else {
            assertEquals(1.5, a.mean)
            assertNull(b.mean)
            assertNull(b.interval)
            assertTrue(reviews.review(ended).eligible.isEmpty())
        }
    }

    @Test fun `orders per buyer excludes cancelled buyers and requires independent contributors`() {
        val id = create().id!!
        val metric = CustomMetric("재구매 빈도", MetricNumerator.VALID_ORDERS, MetricDenominator.ACTIVE_USERS)
        planService.create(id, AnalysisPlanInput("A", 1, 0, primaryMetric = PrimaryMetric.CUSTOM,
            revenueCurrency = "USD", customMetric = metric))
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        fun order(index: Int) = goal(users[index], 1, Revenue(300, "USD"))
        val cancelled = order(11)
        ingest(users + listOf(order(0), order(1), order(1), order(10), order(10), cancelled,
            goal(users[11], 2, Revenue(300, "USD", cancelled.eventId))))
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(3600), ZoneOffset.UTC))
        val (a, b) = analytics.report(id).metricResults
        assertEquals(1.5, a.mean)
        assertEquals(2.0, b.mean)
        assertEquals(1, b.denominator!!.intValueExact())
        assertNull(b.interval)
        assertFalse("B" in reviews.review(ended).eligible)
    }

    @Test fun `items per order rejects missing quantities and never treats an empty denominator as zero`() {
        val id = create().id!!
        val formula = CustomMetric("주문당 수량", MetricNumerator.ITEMS, MetricDenominator.VALID_ORDERS)
        val input = AnalysisPlanInput("A", 24, 0, primaryMetric = PrimaryMetric.CUSTOM, revenueCurrency = "USD", customMetric = formula)
        for (bad in listOf(null, formula.copy(name = " "), formula.copy(version = 2),
            formula.copy(numerator = MetricNumerator.VALID_ORDERS))) {
            assertThrows(IllegalArgumentException::class.java) { planService.create(id, input.copy(customMetric = bad)) }
        }
        planService.create(id, input)
        experimentService.startExperiment(id)
        val start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val users = cohort(start)
        val order = goal(users[10], 1, Revenue(2000, "USD", itemCount = 5))
        ingest(users + order + goal(users[10], 2, Revenue(300, "USD", order.eventId)) +
            goal(users[10], 3, Revenue(1000, "USD", itemCount = 2)) + goal(users[11], 1, Revenue(4000, "USD")))
        val ended = experimentService.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        finalizer.finalizeDue(LocalDateTime.ofInstant(start.plusSeconds(86400), ZoneOffset.UTC))
        val report = analytics.report(id)
        assertEquals(1, report.invalidUsers)
        assertNull(report.metricResults.first().mean)
        assertEquals(3.5, report.metricResults.last().mean)
        assertNull(report.metricResults.last().interval)
        val explanation = explanations.explain(evidenceReader.read(id))
        assertFalse(explanation.ready)
        assertTrue("무효 관측 1명" in explanation.reason)
        assertNull(explanation.observations.single { it.variant == "A" }.value)
        assertTrue(explanation.observations.all { it.difference == null && it.interval == null })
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
        val explained = explanations.explain(evidenceReader.read(id))
        assertFalse(explained.ready)
        assertTrue((explained.warnings + explained.reason).any { "B 0/$target" in it })
        assertEquals(target.toLong(), explained.observations.single { it.variant == "A" }.users)
        assertEquals(0L, explained.observations.single { it.variant == "B" }.users)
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
