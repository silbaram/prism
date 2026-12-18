package io.github.silbaram.prism.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.api.conversion.application.port.`in`.ExposureReference
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionCommand
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionResult
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionUseCase
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import io.github.silbaram.prism.common.rest.dto.config.ConfigResponse
import io.github.silbaram.prism.common.rest.dto.event.*
import io.github.silbaram.prism.common.rest.dto.identity.ExperimentIdentity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import io.github.silbaram.prism.sdk.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import java.net.URI
import java.net.http.*
import java.time.*
import java.util.UUID
import java.util.concurrent.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "prism.api.keys=prism-test-api-key-0123456789abcdef,prism-rotated-api-key-0123456789abcdef",
    "spring.datasource.url=jdbc:h2:mem:local-evaluation;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
    "spring.jpa.properties.hibernate.show_sql=false", "prism.config.cache-ttl=PT0.000000001S"
])
class LocalEvaluationIntegrationTest {
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean lateinit var experiments: ExperimentRepository
    @Autowired lateinit var features: FeatureDefinitionRepository
    @Autowired lateinit var impressions: ImpressionLogRepository
    @Autowired lateinit var plans: AnalysisPlanRepository
    @Autowired lateinit var observations: AnalysisObservationRepository
    @Autowired lateinit var conversions: ConversionLogRepository
    @Autowired lateinit var tracking: TrackConversionUseCase
    @Autowired lateinit var pageViews: PageViewRepository
    @Autowired lateinit var changes: ExperimentChangeRepository
    @Autowired lateinit var qaAssignments: QaAssignmentRepository
    @Autowired lateinit var qaExposures: QaExposureRepository
    @Autowired lateinit var receipts: EventReceiptRepository
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var httpMapper: tools.jackson.databind.json.JsonMapper
    private val mapper = jacksonObjectMapper()
    private lateinit var http: HttpClient
    private val baseUrl get() = "http://localhost:${environment.getProperty("local.server.port")}"

    @BeforeEach
    fun setup() {
        http = HttpClient.newHttpClient()
        observations.deleteAll(); plans.deleteAll()
        pageViews.deleteAll()
        conversions.deleteAll(); impressions.deleteAll(); receipts.deleteAll(); experiments.deleteAll()
        experiments.save(ExperimentEntity(key = "checkout", description = "", goalEventName = "purchase", status = ExperimentStatus.ACTIVE).apply {
            addVariant(VariantEntity(name = "Z", weight = 30))
            addVariant(VariantEntity(name = "A", weight = 70))
        })
    }

    @AfterEach fun closeHttp() { http.shutdownNow() }

    private fun getConfig(etag: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/config")).header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef").GET()
        etag?.let { request.header("If-None-Match", it) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun post(events: List<ClientEvent>): EventsResponse {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/events")).header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef")
            .header("Content-Type", "application/json").timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(EventsRequest(events)))).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        return mapper.readValue(response.body())
    }

    private fun exposure(user: String = "u", variant: String = "A", id: String = UUID.randomUUID().toString()) =
        ClientEvent(id, "exposure", user, "checkout", variant, Instant.now().toString(), "a".repeat(64))
    private fun conversion(exposure: ClientEvent) = ClientEvent(UUID.randomUUID().toString(), "conversion",
        exposure.userId, exposure.experimentKey, exposure.variant, Instant.now().toString(), exposure.configVersion,
        "purchase", exposure.eventId)

    @Test fun `remote conversions distinguish the referenced exposure from the latest and reject mismatches after pause`() {
        val first = impressions.saveAndFlush(ImpressionLogEntity(experimentKey = "checkout", userId = "u", variant = "A"))
        val latest = impressions.saveAndFlush(ImpressionLogEntity(experimentKey = "checkout", userId = "u", variant = "Z"))
        experiments.saveAndFlush(experiments.findByKey("checkout")!!.apply { status = ExperimentStatus.PAUSED })
        val command = TrackConversionCommand("u", "checkout", "purchase", setOf("A", "Z"),
            ExposureReference(first.id!!, "A"))
        for (wrong in listOf(command.copy(userId = "U"), command.copy(experimentKey = "other", supportedVariants = null),
            command.copy(exposure = ExposureReference(latest.id!!, "A")), command.copy(supportedVariants = setOf("A")))) {
            assertEquals(TrackConversionResult.Rejected(wrong), tracking.trackConversion(wrong))
        }
        assertEquals(0L, conversions.count())
        assertEquals(TrackConversionResult.Recorded(command, "A"), tracking.trackConversion(command))
        val byUser = command.copy(exposure = null)
        assertEquals(TrackConversionResult.Recorded(byUser, "Z"), tracking.trackConversion(byUser))
        assertEquals(mapOf(first.id to "A", latest.id to "Z"), conversions.findAll().associate { it.impressionId to it.variant })
    }

    @Test fun `remote goal conversion takes the pending lock and applies late checks only to matching finalized outcomes`() {
        val id = experiments.findByKey("checkout")!!.id!!
        plans.saveAndFlush(AnalysisPlanEntity(id, "Z", 24, 2, createdAt = LocalDateTime.now(ZoneOffset.UTC).minusDays(2)))
        val events = listOf(exposure("open"), exposure("closed").copy(timestamp = Instant.now().minusSeconds(100000).toString()))
        assertTrue(post(events).results.all { it.status == EventStatus.ACCEPTED })
        val rows = observations.findAll().associateBy { it.userId }
        fun track(user: String, name: String) {
            val row = rows.getValue(user)
            val cmd = TrackConversionCommand(user, "checkout", name, exposure = ExposureReference(row.exposureId, row.variant))
            assertEquals(TrackConversionResult.Recorded(cmd, row.variant), tracking.trackConversion(cmd))
        }
        track("open", "purchase")
        assertNull(observations.findById(rows.getValue("open").id).orElseThrow().invalidReason)
        for (row in rows.values) {
            row.outcomeValue = 0
            row.finalizedAt = row.maturesAt
            observations.saveAndFlush(row)
        }
        track("open", "failure")
        track("closed", "purchase")
        assertTrue(observations.findAll().all { it.invalidReason == null })
        track("open", "purchase")
        assertEquals("LATE_CONVERSION_AFTER_FINALIZATION",
            observations.findById(rows.getValue("open").id).orElseThrow().invalidReason)
        assertEquals(4L, conversions.count())
    }

    @Test fun `planned batches preserve first exposure and individual metadata across duplicate and conflicting visits`() {
        val start = LocalDateTime.of(2026, 8, 1, 0, 0)
        val id = experiments.findByKey("checkout")!!.id!!
        plans.saveAndFlush(AnalysisPlanEntity(id, "Z", 24, 2, """{"device":["mobile"]}""", createdAt = start))
        fun visit(user: String, hour: Long, arm: String = "A") =
            exposure(user, arm).copy(timestamp = start.plusHours(hour).toInstant(ZoneOffset.UTC).toString())
        fun submit(vararg events: ClientEvent) {
            assertTrue(post(events.toList()).results.all { it.status == EventStatus.ACCEPTED })
        }
        val first = visit("u", 2)
        val prior = visit("early", -1)
        submit(first, prior)
        assertTrue(post(listOf(first, prior)).results.all { it.status == EventStatus.DUPLICATE })
        assertEquals("EXPOSURE_BEFORE_PLAN", observations.findAll().single { it.userId == "early" }.invalidReason)
        // A repeated user forces the entire fresh insert to roll back and take the per-event path.
        submit(visit("u", 3), visit("second", 4))
        submit(visit("u", 1).copy(analysis = ExposureAnalysisContext(mapOf("device" to "mobile"))), visit("third", 5))
        submit(visit("second", 6, "Z"), visit("fourth", 7))
        val rows = observations.findAll().associateBy { it.userId }
        val original = rows.getValue("u")
        assertEquals(start.plusHours(1), original.exposedAt)
        assertEquals(start.plusHours(27), original.maturesAt)
        assertEquals("""{"device":"mobile"}""", original.segmentsJson)
        assertEquals("MULTIPLE_VARIANTS", rows.getValue("second").invalidReason)
        assertEquals(5, rows.size)
        assertEquals(8L, receipts.count())
        assertEquals(8L, impressions.count())
    }

    @Test fun `direct batches preserve response order and exact replay semantics across the hundred row boundary`() {
        val events = List(103) { exposure("visitor-$it") }
        val purchase = conversion(events.last())
        val request = listOf(purchase) + events
        val response = post(request).results
        assertEquals(request.map { it.eventId }, response.map { it.eventId })
        assertTrue(response.all { it.status == EventStatus.ACCEPTED })
        assertEquals(impressions.findByEventId(events.last().eventId)!!.id, conversions.findAll().single().impressionId)
        val replay = listOf(events.first(), events.last().copy(userId = "different"), exposure("new"))
        assertEquals(listOf(EventStatus.DUPLICATE, EventStatus.REJECTED, EventStatus.ACCEPTED),
            post(replay).results.map { it.status })
        assertEquals(104L, impressions.count())
        assertEquals(105L, receipts.count())
    }

    @Test fun `failed batch insert rolls back all receipts before isolating the conflicting exposure`() {
        val conflict = exposure("collision")
        impressions.saveAndFlush(ImpressionLogEntity(experimentKey = "checkout", variant = "A", userId = conflict.userId,
            eventId = conflict.eventId))
        val good = exposure("valid")
        assertEquals(listOf(EventStatus.ACCEPTED, EventStatus.RETRY),
            post(listOf(good, conflict)).results.map { it.status })
        assertEquals(2L, impressions.count())
        assertEquals(listOf(good.eventId), receipts.findAll().map { it.eventId })
        assertEquals(listOf(EventStatus.DUPLICATE, EventStatus.REJECTED, EventStatus.ACCEPTED),
            post(listOf(good, exposure("unknown").copy(experimentKey = "missing"), exposure("other"))).results.map { it.status })
    }

    @Test fun `direct conversions preserve order attribution and replay across batches`() {
        val visits = List(103) { exposure("buyer-$it") }
        val purchases = visits.map(::conversion) + conversion(visits.first())
        val request = purchases + visits
        val result = post(request).results
        assertEquals(request.map { it.eventId }, result.map { it.eventId })
        assertTrue(result.all { it.status == EventStatus.ACCEPTED })
        val links = impressions.findAll().associate { it.eventId to it.id }
        assertEquals(purchases.associate { it.eventId to links.getValue(it.exposureEventId) },
            conversions.findAll().associate { it.eventId to it.impressionId })

        val replay = listOf(purchases.first(), purchases.last().copy(eventName = "changed"), conversion(visits.last()))
        assertEquals(listOf(EventStatus.DUPLICATE, EventStatus.REJECTED, EventStatus.ACCEPTED),
            post(replay).results.map { it.status })
        assertEquals(105L, conversions.count())
    }

    @Test fun `a missing or mismatched reference never reserves the ID or drops valid conversions`() {
        val visit = exposure()
        val missing = exposure("other")
        val purchases = listOf(conversion(visit), conversion(missing), conversion(visit).copy(userId = "u "),
            conversion(visit).copy(variant = "Z"), conversion(visit).copy(experimentKey = "other"),
            conversion(visit).copy(configVersion = "b".repeat(64)), conversion(visit))
        assertEquals(listOf(EventStatus.ACCEPTED, EventStatus.RETRY, EventStatus.REJECTED, EventStatus.REJECTED,
            EventStatus.REJECTED, EventStatus.REJECTED, EventStatus.ACCEPTED, EventStatus.ACCEPTED),
            post(purchases + visit).results.map { it.status })
        assertEquals(3L, receipts.count())
        assertTrue(post(listOf(missing, purchases[1], conversion(visit))).results.all { it.status == EventStatus.ACCEPTED })
        assertEquals(4L, conversions.count())
    }

    @Test fun `monetary conversions and refunds are atomic replayable and exposure bound`() {
        val exposure = exposure()
        val order = conversion(exposure).copy(extensions = mapOf("revenue" to Revenue(10000, "KRW", itemCount = 3).metadata()))
        fun refund(amount: Long, currency: String = "KRW") = conversion(exposure).copy(
            extensions = mapOf("revenue" to Revenue(amount, currency, order.eventId).metadata()))
        fun send(e: ClientEvent) = post(listOf(e)).results.single().status
        val partial = refund(3000)
        assertEquals(EventStatus.ACCEPTED, send(exposure))
        assertEquals(EventStatus.RETRY, send(partial))
        assertTrue(post(listOf(partial, order)).results.all { it.status == EventStatus.ACCEPTED })
        assertEquals(EventStatus.DUPLICATE, send(partial))
        assertEquals(EventStatus.REJECTED, send(refund(7001)))
        assertEquals(EventStatus.REJECTED, send(refund(1, "USD")))
        val other = exposure("other")
        assertEquals(EventStatus.ACCEPTED, send(other))
        assertEquals(EventStatus.REJECTED, send(refund(1).copy(userId = "other", exposureEventId = other.eventId)))
        val attempts = (1..2).map { CompletableFuture.supplyAsync { send(refund(7000)) } }.map { it.get(10, TimeUnit.SECONDS) }
        assertEquals(setOf(EventStatus.ACCEPTED, EventStatus.REJECTED), attempts.toSet())
        assertEquals(10000L, conversions.findAll().single().refundedMinor)
        assertEquals(3, conversions.findAll().single().itemCount)
        for (invalid in listOf(-1, 0, 1.2, "123", 2147483648L)) {
            assertEquals(EventStatus.REJECTED, send(conversion(exposure).copy(extensions =
                mapOf("revenue" to mapOf("amountMinor" to 500, "currency" to "USD", "itemCount" to invalid)))))
        }
        for (invalid in listOf(-1, 0, 1.2, "123")) {
            assertEquals(EventStatus.REJECTED, send(conversion(exposure).copy(extensions =
                mapOf("revenue" to mapOf("amountMinor" to invalid, "currency" to "USD")))))
        }
    }

    @Test fun `session page views keep exposure attribution and stay outside the conversion count`() {
        val context = PageViewContext(UUID.randomUUID().toString(), "/checkout", "/products", "Search.Example",
            "search", "cpc", "spring")
        val exposure = exposure("session-user")
        val page = exposure.copy(eventId = UUID.randomUUID().toString(), type = PAGE_VIEW_EVENT,
            exposureEventId = exposure.eventId, extensions = mapOf(PAGE_VIEW_CONTEXT to context.metadata()))

        assertEquals(EventStatus.RETRY, post(listOf(page)).results.single().status)
        assertEquals(listOf(EventStatus.ACCEPTED, EventStatus.ACCEPTED), post(listOf(page, exposure)).results.map { it.status })
        assertEquals(EventStatus.DUPLICATE, post(listOf(page)).results.single().status)
        assertEquals(EventStatus.REJECTED, post(listOf(page.copy(eventId = UUID.randomUUID().toString(), variant = "Z"))).results.single().status)
        val invalid = page.copy(eventId = UUID.randomUUID().toString(),
            extensions = mapOf(PAGE_VIEW_CONTEXT to context.copy(path = "/checkout?token=private").metadata()))
        assertEquals(EventStatus.REJECTED, post(listOf(invalid)).results.single().status)

        val stored = pageViews.findAll().single()
        assertEquals(context.sessionId, stored.sessionId)
        assertEquals("/products", stored.entryPath)
        assertEquals("search.example", stored.referrerHost)
        assertEquals("spring", stored.utmCampaign)
        assertEquals(impressions.findByEventId(exposure.eventId)?.id, stored.impressionId)

        PrismClient(baseUrl, "prism-test-api-key-0123456789abcdef").use { client ->
            val experiments = PrismExperimentClient(client)
            val outcome = experiments.assign("sdk-session-user", "checkout")
            assertTrue(outcome.assigned)
            val firstAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val secondAt = firstAt.plusNanos(1_000)
            assertTrue(experiments.trackPageView(outcome, context.copy(path = "/later"), secondAt))
            assertTrue(experiments.trackPageView(outcome, context.copy(path = "/first"), firstAt))
            assertFalse(experiments.trackPageView(outcome, context, Instant.EPOCH))
            assertTrue(experiments.trackPageView(outcome, context.copy(path = "/sdk")))
            assertFalse(experiments.trackPageView(outcome, context.copy(path = "https://other.example")))
            assertTrue(client.flush())
            val delayed = pageViews.findAll().filter { it.path in setOf("/first", "/later") }.sortedBy { it.occurredAt }
            assertEquals(listOf("/first", "/later"), delayed.map { it.path })
            assertEquals(listOf(firstAt, secondAt), delayed.map { it.occurredAt.toInstant(ZoneOffset.UTC) })
        }
        assertEquals(setOf("/checkout", "/sdk", "/first", "/later"), pageViews.findAll().map { it.path }.toSet())
        assertEquals(0L, conversions.count())
    }

    @Test fun `QA SDK previews designated variants and keeps QA evidence outside experiment metrics`() {
        val draft = experiments.save(ExperimentEntity(key = "checkout-draft", description = "", goalEventName = "purchase",
            featureKey = "checkout.summary").apply {
            addVariant(VariantEntity(name = "A", weight = 100, settingsJson = """{"layout":"standard"}"""))
            addVariant(VariantEntity(name = "B", weight = 0, settingsJson = """{"layout":"compact"}"""))
        })
        val scheduled = experiments.save(ExperimentEntity(key = "checkout-scheduled", description = "",
            status = ExperimentStatus.SCHEDULED, startsAt = LocalDateTime.now(ZoneOffset.UTC).plusDays(1), goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "B", weight = 100))
        })
        val expires = LocalDateTime.now(ZoneOffset.UTC).plusDays(1)
        val assignment = qaAssignments.save(QaAssignmentEntity(experiment = draft, userId = "qa", variant = "B", expiresAt = expires))
        qaAssignments.save(QaAssignmentEntity(experiment = scheduled, userId = "qa", variant = "B", expiresAt = expires))
        qaAssignments.save(QaAssignmentEntity(experiment = draft, userId = "expired", variant = "A", expiresAt = expires.minusDays(2)))

        PrismClient(baseUrl, "prism-test-api-key-0123456789abcdef").use { client ->
            assertNull(client.evaluateQa("QA", draft.key))
            assertNull(client.evaluateQa("expired", draft.key))
            assertNull(client.evaluateQa("qa", "checkout"))
            assertNull(client.evaluateFeature("qa", "checkout.summary", mapOf("layout" to "default")).experimentKey)
            assertEquals("B", client.evaluateQa("qa", scheduled.key)?.variant)
            val preview = requireNotNull(client.evaluateQa("qa", draft.key))
            assertEquals("B", preview.variant)
            assertEquals(mapOf("layout" to "compact"), preview.settings)
            assertEquals(0L, qaExposures.count())
            assertFalse(client.trackQaConversion(preview, "purchase"))
            assertTrue(client.recordQaExposure(preview))
            assertTrue(client.recordQaExposure(preview))
            assertFalse(client.trackQaConversion(preview, "wrong"))
            assertTrue(client.trackQaConversion(preview, "purchase"))
            assertTrue(client.trackQaConversion(preview, "purchase"))
            assertEquals(1L, qaExposures.count())
            assertNotNull(qaExposures.findById(preview.exposure.id).orElseThrow().convertedAt)
            assertEquals(0L, impressions.count())
            assertEquals(0L, conversions.count())

            assignment.variant = "A"
            qaAssignments.save(assignment)
            assertFalse(client.recordQaExposure(preview))
            assertFalse(client.trackQaConversion(preview, "purchase"))
            assertEquals("A", client.evaluateQa("qa", draft.key)?.variant)
        }
    }

    @Test fun `identity preserves guest exposure and purchase across login and another device`() {
        val guest = ExperimentIdentity.newAnonymousId()
        val account = UUID.randomUUID().toString()
        val key = "prism-test-api-key-0123456789abcdef"
        PrismClient(baseUrl, key).use { first ->
            val original = first.assign(guest, "checkout")
            assertNotNull(original.variant)
            assertTrue(first.flush())
            val linked = first.resolveIdentity(account, guest) as IdentityResolution.Resolved
            assertEquals(guest, linked.userId)
            assertEquals(linked, first.resolveIdentity(account, guest))
            assertEquals(IdentityResolution.Conflict, first.resolveIdentity(account, ExperimentIdentity.newAnonymousId()))
            assertEquals(IdentityResolution.Conflict, first.resolveIdentity("other-$account", guest))
            assertTrue(first.trackConversion(original, "purchase"))
            assertTrue(first.flush())
            PrismClient(baseUrl, options = PrismClientOptions(apiKey = key, evaluationMode = EvaluationMode.REMOTE)).use { next ->
                val resolved = next.resolveIdentity(account) as IdentityResolution.Resolved
                assertEquals(linked, resolved)
                assertEquals(original.variant, next.assign(resolved.userId, "checkout").variant)
            }
        }
        assertEquals(2L, impressions.count())
        assertEquals(1L, impressions.countExposedUsers("checkout"))
        assertEquals(impressions.findAll().minOf { it.id!! }, conversions.findAll().single().impressionId)
    }

    @Test fun `identity requires SDK authentication and refuses malformed links without binding the account`() {
        val account = UUID.randomUUID().toString()
        val guest = ExperimentIdentity.newAnonymousId()
        val body = mapOf("accountId" to account)
        fun resolve(input: Map<String, Any?>, authenticated: Boolean = true) =
            apiPost("identities/resolve", input, authenticated)
        assertEquals(401, resolve(body, false).statusCode())
        for (bad in listOf(null, "", "member:" + UUID.randomUUID(), 17, guest.uppercase())) {
            assertEquals(400, resolve(body + ("anonymousId" to bad)).statusCode())
        }
        for (bad in listOf("", " ", "abc@example.com", 17, "x".repeat(129))) {
            assertEquals(400, resolve(mapOf("accountId" to bad)).statusCode())
        }
        assertEquals(400, resolve(body + ("anonId" to guest)).statusCode())
        val linked = resolve(body + ("anonymousId" to guest))
        assertEquals(200, linked.statusCode())
        assertTrue(linked.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        assertEquals(mapOf("userId" to guest), mapper.readValue<Map<String, String>>(linked.body()))
        assertEquals(0L, impressions.count())
    }

    @Test fun `concurrent identity requests choose only one owner and retry the same binding`() {
        val key = "prism-test-api-key-0123456789abcdef"
        val account = UUID.randomUUID().toString()
        val guest = ExperimentIdentity.newAnonymousId()
        PrismClient(baseUrl, key).use { client ->
            Executors.newFixedThreadPool(8).use { pool ->
                fun race(request: (Int) -> IdentityResolution): List<IdentityResolution> {
                    val start = CyclicBarrier(8)
                    return (1..8).map { i -> pool.submit(Callable {
                        start.await(10, TimeUnit.SECONDS)
                        request(i)
                    }) }.map { it.get(15, TimeUnit.SECONDS) }
                }
                val results = race { client.resolveIdentity("$account-$it", guest) }
                assertEquals(1, results.count { it == IdentityResolution.Resolved(guest) })
                assertEquals(7, results.count { it == IdentityResolution.Conflict })
                val ids = race { client.resolveIdentity(account) }.distinct()
                assertEquals(1, ids.size)
                assertTrue((ids.single() as IdentityResolution.Resolved).userId.startsWith("member:"))
                assertEquals(IdentityResolution.Conflict, client.resolveIdentity(account, ExperimentIdentity.newAnonymousId()))
            }
        }
    }

    private fun featurePost(path: String, body: Any, authenticated: Boolean = true) =
        apiPost("features/$path", body, authenticated)

    private fun apiPost(path: String, body: Any, authenticated: Boolean): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("$baseUrl/v1/$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
        if (authenticated) builder.header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef")
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test fun `HTTP feature evaluation matches LOCAL and keeps original exposure through a successor experiment`() {
        val feature = "http.checkout"
        val active = experiments.saveAndFlush(ExperimentEntity(key = "http-copy-v1", description = "", goalEventName = "purchase",
            status = ExperimentStatus.ACTIVE, featureKey = feature).apply {
            addTargetingRule(TargetingRuleEntity(expression = """prism:v1:{"attribute":"country","op":"eq","value":"KR"}"""))
            addVariant(VariantEntity(name = "A", weight = 50, settingsJson = """{"items":2}"""))
            addVariant(VariantEntity(name = "B", weight = 50, settingsJson = """{"items":3}"""))
        })
        val release = features.saveAndFlush(FeatureDefinitionEntity(feature, "", """{"items":{"default":1}}""").apply {
            liveSettingsJson = """{"items":4}"""
        })
        try {
            val defaults = mapOf("items" to 1)
            val attributes = mapOf("country" to "KR")
            val body = mapOf("featureKey" to feature, "userId" to "buyer", "defaults" to defaults, "attributes" to attributes)
            fun evaluate(input: Map<String, Any>): com.fasterxml.jackson.databind.JsonNode {
                val response = featurePost("evaluate", input)
                assertEquals(200, response.statusCode(), response.body())
                assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
                return mapper.readTree(response.body())
            }
            fun submit(path: String, event: Any): EventStatus {
                val response = featurePost(path, event)
                assertEquals(200, response.statusCode(), response.body())
                return mapper.readValue<EventResult>(response.body()).status
            }

            val assigned = evaluate(body)
            val decision = assigned.required("decision")
            PrismClient(baseUrl, "prism-test-api-key-0123456789abcdef").use { client ->
                val local = client.evaluateFeature("buyer", feature, defaults, attributes)
                assertEquals(local.variant, decision.required("variant").asText())
                assertEquals(local.values, mapper.convertValue(assigned.required("values"), Map::class.java))
            }
            assertEquals("EXPERIMENT", assigned.required("source").asText())
            assertEquals("ASSIGNED", assigned.required("reason").textValue())
            val excluded = evaluate(body - "attributes")
            assertEquals("LIVE", excluded.required("source").asText())
            assertEquals("NOT_ELIGIBLE", excluded.required("reason").textValue())
            assertEquals(4, excluded.required("values").required("items").intValue())
            assertTrue(excluded.required("decision").isNull)
            val mismatch = evaluate(body + ("defaults" to mapOf("items" to "one")))
            assertEquals("DEFAULT", mismatch.required("source").asText())
            assertEquals("SETTINGS_MISMATCH", mismatch.required("reason").textValue())
            assertEquals("one", mismatch.required("values").required("items").textValue())
            assertTrue(mismatch.required("decision").isNull)
            assertEquals(0L, impressions.count())

            val exposure = mapOf("decision" to decision, "timestamp" to Instant.now().toString())
            val purchase = mapOf("decision" to decision, "timestamp" to Instant.now().toString(),
                "revenue" to mapOf("amountMinor" to 3250, "currency" to "USD"),
                "eventName" to "purchase", "eventId" to UUID.randomUUID().toString())
            assertEquals(EventStatus.RETRY, submit("conversions", purchase))
            assertEquals(EventStatus.ACCEPTED, submit("exposures", exposure))
            assertEquals(EventStatus.DUPLICATE, submit("exposures", exposure))
            active.status = ExperimentStatus.ENDED
            experiments.saveAndFlush(active)
            experiments.saveAndFlush(ExperimentEntity(key = "http-copy-v2", description = "", goalEventName = "purchase",
                status = ExperimentStatus.ACTIVE, featureKey = feature).apply {
                addVariant(VariantEntity(name = "next", weight = 100, settingsJson = """{"items":5}"""))
            })
            assertEquals("http-copy-v2", evaluate(body).required("decision").required("experimentKey").textValue())
            assertEquals(EventStatus.ACCEPTED, submit("conversions", purchase))
            assertEquals(EventStatus.DUPLICATE, submit("conversions", purchase))
            assertEquals(EventStatus.REJECTED, submit("conversions", purchase + ("eventName" to "different")))
            val impression = impressions.findAll().single()
            val conversion = conversions.findAll().single()
            assertEquals(active.key, conversion.experimentKey)
            assertEquals(impression.id, conversion.impressionId)
            assertEquals(decision.required("variant").textValue(), conversion.variant)
        } finally {
            features.delete(release)
        }
    }

    @Test fun `HTTP features require an SDK key and valid typed defaults`() {
        val body = mapOf("userId" to "buyer", "featureKey" to "http.missing", "defaults" to mapOf("items" to 1))
        for (path in listOf("evaluate", "exposures", "conversions"))
            assertEquals(401, featurePost(path, body, authenticated = false).statusCode())
        for (invalid in listOf(null, 1.5, 2147483648L, listOf(1), "x".repeat(501)))
            assertEquals(400, featurePost("evaluate", body + ("defaults" to mapOf("items" to invalid))).statusCode())
        assertEquals(400, featurePost("evaluate", body + ("userId" to " ")).statusCode())
        assertEquals(400, featurePost("evaluate", body + ("featureKey" to "bad key")).statusCode())
        val unknown = mapper.readTree(featurePost("evaluate", body).body())
        assertEquals("DEFAULT", unknown.required("source").textValue())
        assertEquals("NO_ACTIVE_EXPERIMENT", unknown.required("reason").textValue())
        assertTrue(unknown.required("decision").isNull)
        assertEquals(1, unknown.required("values").required("items").intValue())
    }

    @Test fun `feature settings are included and SDK events retain the real experiment key`() {
        experiments.save(ExperimentEntity(key = "checkout-copy-v1", description = "", goalEventName = "purchase",
            status = ExperimentStatus.ACTIVE, featureKey = "checkout.summary").apply {
            addVariant(VariantEntity(name = "compact", weight = 100, settingsJson = """{"layout":"compact","showSummary":false,"items":2}"""))
        })
        val config = getConfig()
        val feature = mapper.readValue<ConfigResponse>(config.body()).experiments.single { it.featureKey != null }
        assertEquals("checkout.summary", feature.featureKey)
        assertEquals(304, getConfig(config.headers().firstValue("ETag").orElseThrow()).statusCode())
        val remote = http.send(HttpRequest.newBuilder(URI.create("$baseUrl/v1/assign"))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""{"userId":"remote","experimentKey":"checkout-copy-v1"}"""))
            .header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef").build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, remote.statusCode())
        assertNull(mapper.readValue<AssignmentResponse>(remote.body()).variant)

        val options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")
        PrismClient(baseUrl, Duration.ofSeconds(2), options).use { client ->
            assertNull(client.assign("direct-user", "checkout-copy-v1").variant)
            val evaluation = client.evaluateFeature("feature-user", "checkout.summary",
                mapOf("layout" to "standard", "showSummary" to true, "items" to 3))
            assertEquals("checkout-copy-v1", evaluation.experimentKey)
            assertEquals(mapOf("layout" to "compact", "showSummary" to false, "items" to 2), evaluation.values)
            assertEquals(0L, impressions.count())
            val exposure = requireNotNull(client.recordFeatureExposure(evaluation))
            assertTrue(client.trackConversion(exposure, "purchase"))
            assertTrue(client.flush())
            assertEquals(1L, impressions.count())
            assertEquals(1L, conversions.count())
        }
    }

    @Test fun `released settings survive experiment end and rollback without tracking baseline visitors`() {
        val key = "release.checkout"
        val defaults = mapOf("layout" to "standard")
        val compact = mapOf("layout" to "compact")
        val active = experiments.save(ExperimentEntity(key = "layout-test", description = "", goalEventName = "purchase",
            status = ExperimentStatus.ACTIVE, featureKey = key).apply {
            addVariant(VariantEntity(name = "B", weight = 100, settingsJson = """{"layout":"compact"}"""))
        })
        val definition = features.saveAndFlush(FeatureDefinitionEntity(key, "Checkout", """{"layout":{"default":"standard"}}"""))
        val options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")
        PrismClient(baseUrl, Duration.ofSeconds(2), options).use { client ->
            val prior = client.evaluateFeature("before", key, defaults)
            assertEquals(active.key, prior.experimentKey)
            val exposure = requireNotNull(client.recordFeatureExposure(prior))
            assertTrue(client.flush())
            val delayed = client.evaluateFeature("slow-render", key, defaults)
            active.status = ExperimentStatus.ENDED
            experiments.saveAndFlush(active)
            definition.liveExperimentId = active.id
            definition.liveSettingsJson = """{"layout":"compact"}"""
            val released = features.saveAndFlush(definition)
            assertTrue(client.refreshConfig())
            val baseline = client.evaluateFeature("after", key, defaults)
            assertEquals(compact, baseline.values)
            assertNull(baseline.experimentKey)
            assertNull(baseline.variant)
            assertNull(client.recordFeatureExposure(baseline))
            assertNull(client.recordFeatureExposure(delayed))
            assertEquals(mapOf("layout" to 1), client.evaluateFeature("after", key, mapOf("layout" to 1)).values)
            assertTrue(client.trackConversion(exposure, "purchase"))
            assertTrue(client.flush())
            assertEquals(1L, impressions.count())
            assertEquals(1L, conversions.count())

            val response = getConfig()
            val etag = response.headers().firstValue("ETag").orElseThrow()
            assertEquals(compact, mapper.readValue<ConfigResponse>(response.body()).liveFeatures[key])
            assertEquals(304, getConfig(etag).statusCode())
            val next = experiments.save(ExperimentEntity(key = "next-layout", description = "", goalEventName = "purchase",
                status = ExperimentStatus.ACTIVE, featureKey = key, trafficAllocation = 0).apply {
                addVariant(VariantEntity(name = "C", weight = 100, settingsJson = """{"layout":"wide"}"""))
            })
            assertTrue(client.refreshConfig())
            val excluded = client.evaluateFeature("excluded", key, defaults)
            assertEquals(compact, excluded.values)
            assertNull(client.recordFeatureExposure(excluded))
            next.trafficAllocation = 100
            val expanded = experiments.saveAndFlush(next)
            assertTrue(client.refreshConfig())
            val included = client.evaluateFeature("eligible", key, defaults)
            assertEquals(mapOf("layout" to "wide"), included.values)
            assertEquals(next.key, included.experimentKey)
            expanded.status = ExperimentStatus.ENDED
            experiments.saveAndFlush(expanded)
            val beforeRollback = getConfig().headers().firstValue("ETag").orElseThrow()
            released.liveSettingsJson = null
            released.liveExperimentId = null
            features.saveAndFlush(released)
            assertEquals(200, getConfig(beforeRollback).statusCode())
            assertTrue(client.refreshConfig())
            val restored = client.evaluateFeature("restored", key, defaults)
            assertEquals(defaults, restored.values)
            assertNull(client.recordFeatureExposure(restored))
        }
    }

    @Test fun `future JSON fields retain their values and participate in idempotency hashes`() {
        val event = exposure("future").copy(extensions = linkedMapOf("future_meta" to linkedMapOf(
            "amount" to java.math.BigDecimal("0.12345678901234567890123456789"), "trace" to listOf("abc", null, true)),
            "extensions" to mapOf("nested" to "preserved")))
        val decoded = httpMapper.readValue(mapper.writeValueAsString(EventsRequest(listOf(event))), EventsRequest::class.java).events.single()
        assertEquals(mapper.writeValueAsString(event), mapper.writeValueAsString(decoded))
        val pipelineMapper = jacksonObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        val roundTrip = pipelineMapper.readValue<ClientEvent>(pipelineMapper.writeValueAsBytes(decoded))
        assertEquals(mapper.writeValueAsString(event), pipelineMapper.writeValueAsString(roundTrip))
        org.mockito.Mockito.clearInvocations(experiments)
        assertEquals(EventStatus.ACCEPTED, post(listOf(event)).results.single().status)
        org.mockito.Mockito.verify(experiments, org.mockito.Mockito.times(1)).findByKey(event.experimentKey)
        val sorted = mapper.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        val expectedHash = java.security.MessageDigest.getInstance("SHA-256").digest(sorted.writeValueAsBytes(event))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedHash, receipts.findById(event.eventId).orElseThrow().payloadHash)
        assertEquals(EventStatus.DUPLICATE, post(listOf(event)).results.single().status)
        assertEquals(EventStatus.REJECTED, post(listOf(event.copy(extensions = mapOf("future_meta" to "changed")))).results.single().status)
    }

    @Test fun `future fields survive arbitrary field order and repeated decoding across mapper versions`() {
        val pipelineMapper = jacksonObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        val event = exposure("round-trip").copy(extensions = linkedMapOf(
            "extensionFields" to mapOf("nullable" to null, "array" to listOf(1, true, "s")),
            "extensions" to "literal extension name",
            "future" to mapOf("tiny" to java.math.BigDecimal("1e-400"),
                "large" to java.math.BigInteger("1234567890123456789012345678901234567890"))))
        val expected = pipelineMapper.writeValueAsString(event)
        val fields = pipelineMapper.readValue<LinkedHashMap<String, Any?>>(expected).entries.toList()
        listOf(fields, fields.reversed(), fields.drop(7) + fields.take(7)).forEach { ordered ->
            var json = pipelineMapper.writeValueAsString(ordered.associate { it.key to it.value })
            repeat(3) {
                val httpEvent = httpMapper.readValue(json, ClientEvent::class.java)
                json = pipelineMapper.writeValueAsString(pipelineMapper.readValue<ClientEvent>(pipelineMapper.writeValueAsBytes(httpEvent)))
                assertEquals(expected, json)
            }
        }
    }

    @Test fun `event retries ignore object order but preserve array order and detect conflicting values`() {
        val segments = linkedMapOf("region" to "east", "device" to "mobile")
        val nested = linkedMapOf("z" to "last", "a" to "first")
        val event = exposure("ordered").copy(analysis = ExposureAnalysisContext(segments), extensions = mapOf(
            "future" to listOf(nested, 3)))
        val reordered = event.copy(analysis = ExposureAnalysisContext(segments.toSortedMap()),
            extensions = mapOf("future" to listOf(nested.toSortedMap(), 3)))
        assertEquals(EventStatus.ACCEPTED, post(listOf(event)).results.single().status)
        assertEquals(EventStatus.DUPLICATE, post(listOf(reordered)).results.single().status)
        assertEquals(EventStatus.REJECTED, post(listOf(event.copy(extensions = mapOf("future" to listOf(3, nested))))).results.single().status)
        assertEquals(EventStatus.REJECTED, post(listOf(event.copy(userId = "other"))).results.single().status)
        assertEquals(EventStatus.DUPLICATE, post(listOf(event)).results.single().status)
        assertEquals(1L, impressions.count())
        assertEquals(1L, receipts.count())
    }

    @Test fun `extension limits reject only the invalid events in a batch`() {
        val large = exposure("large").copy(extensions = mapOf("future" to "x".repeat(16385)))
        val many = exposure("many").copy(extensions = (1..17).associate { "field$it" to it })
        val valid = exposure("valid-extension").copy(extensions = mapOf("future" to null))
        assertEquals(listOf(EventStatus.REJECTED, EventStatus.REJECTED, EventStatus.ACCEPTED),
            post(listOf(large, many, valid)).results.map { it.status })
        assertEquals(1, impressions.count())
        assertEquals(1, receipts.count())
    }

    @Test fun `HTTP batch rejects an unrepresentable baseline instant and still accepts its valid event`() {
        val invalid = exposure("invalid-time").copy(analysis = ExposureAnalysisContext(baselineValue = 1.0,
            baselineMeasuredAt = "+1000000000-01-01T00:00:00Z"))
        val valid = exposure("valid-time")
        assertEquals(listOf(EventStatus.REJECTED, EventStatus.ACCEPTED), post(listOf(invalid, valid)).results.map { it.status })
        assertNull(impressions.findByEventId(invalid.eventId))
        assertNotNull(impressions.findByEventId(valid.eventId))
    }

    @Test
    fun `all SDK routes require a valid header key and support overlapping rotation keys`() {
        listOf("/v1/config", "/v1/assign", "/v1/assignments?userId=u&experimentKey=checkout&order=RECORDED",
            "/v1/events", "/v1/conversions").forEach { path ->
            val request = HttpRequest.newBuilder(URI.create("$baseUrl$path"))
            if (path in listOf("/v1/assign", "/v1/events", "/v1/conversions")) request.POST(HttpRequest.BodyPublishers.ofString("{}"))
            assertEquals(401, http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode(), path)
        }
        val wrong = HttpRequest.newBuilder(URI.create("$baseUrl/v1/config")).header("X-Prism-Api-Key", "wrong").GET().build()
        assertEquals(401, http.send(wrong, HttpResponse.BodyHandlers.ofString()).statusCode())
        val rotated = HttpRequest.newBuilder(URI.create("$baseUrl/v1/config"))
            .header("X-Prism-Api-Key", "prism-rotated-api-key-0123456789abcdef").GET().build()
        assertEquals(200, http.send(rotated, HttpResponse.BodyHandlers.ofString()).statusCode())
        val duplicate = HttpRequest.newBuilder(URI.create("$baseUrl/v1/config"))
            .header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef")
            .header("X-Prism-Api-Key", "prism-rotated-api-key-0123456789abcdef").GET().build()
        assertEquals(401, http.send(duplicate, HttpResponse.BodyHandlers.ofString()).statusCode())
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create("$baseUrl/v1/config")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).statusCode())
        assertEquals(0, impressions.count())
        assertEquals(0, conversions.count())
    }

    @Test
    fun `periods and participation propagate to local and remote assignment without recording nonparticipants`() {
        val experiment = experiments.findByKey("checkout")!!
        experiment.trafficAllocation = 0
        val excluded = experiments.save(experiment)
        val configuration = mapper.readValue<ConfigResponse>(getConfig().body())
        assertEquals(0, configuration.experiments.single().trafficAllocation)
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { local ->
            PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef", evaluationMode = EvaluationMode.REMOTE)).use { remote ->
                assertNull(local.assign("u", "checkout", mapOf("age" to 25, "country" to "KR")).variant)
                assertNull(remote.assign("u", "checkout").variant)
            }
        }
        excluded.trafficAllocation = 100
        excluded.endsAt = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1)
        experiments.save(excluded)
        assertNotNull(mapper.readValue<ConfigResponse>(getConfig().body()).experiments.single().endsAt)
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { client ->
            assertNull(client.assign("u", "checkout", mapOf("age" to 25, "country" to "KR")).variant)
        }
        assertEquals(0, impressions.count())
    }

    @Test
    fun `config exports only active experiments with stable variant order and content etags`() {
        ExperimentStatus.entries.filter { it != ExperimentStatus.ACTIVE }.forEach { status ->
            experiments.save(ExperimentEntity(key = status.name, description = "", status = status, goalEventName = "purchase").apply {
                addVariant(VariantEntity(name = "B", weight = 100))
            })
        }
        val response = getConfig()
        assertEquals(200, response.statusCode())
        val config = mapper.readValue<ConfigResponse>(response.body())
        assertEquals(listOf("checkout"), config.experiments.map { it.key })
        assertEquals(listOf("Z", "A"), config.experiments.single().variants.map { it.name })
        assertEquals("purchase", config.experiments.single().goalEventName)
        val etag = response.headers().firstValue("ETag").orElseThrow()
        assertEquals("\"${config.revision}-${config.version}\"", etag)
        assertEquals(304, getConfig(etag).statusCode())
        assertEquals(304, getConfig("W/$etag").statusCode())
        val entity = experiments.findByKey("checkout")!!
        entity.status = ExperimentStatus.ENDED
        experiments.save(entity)
        val changed = getConfig(etag)
        assertEquals(200, changed.statusCode())
        assertTrue(mapper.readValue<ConfigResponse>(changed.body()).experiments.isEmpty())
        assertNotEquals(etag, changed.headers().firstValue("ETag").orElseThrow())
    }

    @Test
    fun `polling and an open stream both publish a newer revision for unchanged active definitions`() {
        val initial = getConfig()
        val etag = initial.headers().firstValue("ETag").orElseThrow()
        val first = mapper.readValue<ConfigResponse>(initial.body())
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/config/stream"))
            .timeout(Duration.ofSeconds(8)).header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef").GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        assertEquals(200, response.statusCode())
        response.body().bufferedReader().use { reader ->
            fun nextConfig(): ConfigResponse = CompletableFuture.supplyAsync {
                val line = generateSequence(reader::readLine).first { it.startsWith("data:") }
                mapper.readValue<ConfigResponse>(line.substringAfter(':'))
            }.get(8, TimeUnit.SECONDS)
            assertEquals(first, nextConfig())
            val revision = changes.saveAndFlush(ExperimentChangeEntity(experimentId = 0, experimentKey = "@population",
                action = "CREATE_LAYER", beforeSnapshot = null, afterSnapshot = "{}", actor = "test")).id!!
            val updated = getConfig(etag)
            assertEquals(200, updated.statusCode())
            val expected = first.copy(revision = revision)
            assertEquals(expected, mapper.readValue<ConfigResponse>(updated.body()))
            assertEquals(expected, nextConfig())
            assertEquals(304, getConfig(updated.headers().firstValue("ETag").orElseThrow()).statusCode())
        }
    }

    @Test
    fun `SDK locally evaluates targeting and batch events appear in existing metric queries`() {
        experiments.save(ExperimentEntity(key = "targeted", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "T", weight = 100))
            addTargetingRule(TargetingRuleEntity(expression = """prism:v1:{"all":[{"attribute":"age","op":"gte","value":20},{"attribute":"country","op":"eq","value":"KR"}]}"""))
        })
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef", configSyncInterval = Duration.ofHours(1),
            eventFlushInterval = Duration.ofHours(1))).use { local ->
            assertNull(local.evaluate("young", "targeted", mapOf("age" to 10, "country" to "KR")).variant)
            val target = local.evaluate("adult", "targeted", mapOf("age" to 25, "country" to "KR"))
            assertEquals("T", target.variant)
            assertEquals(0L, impressions.count())
            assertFalse(local.trackConversion("adult", "targeted", "purchase"))
            assertTrue(local.recordExposure(target))
            assertTrue(local.trackConversion("adult", "targeted", "purchase"))
            val assignment = local.assign("buyer", "checkout")
            assertTrue(local.trackConversion("buyer", "checkout", "purchase"))
            assertEquals(0L, impressions.count())
            assertEquals(0L, conversions.count())
            assertTrue(local.flush())
            assertEquals(2L, impressions.count())
            assertEquals(2L, conversions.count())
            val stats = conversions.countConversionsByVariant("checkout", "purchase").single()
            assertEquals(assignment.variant, stats[0])
            assertEquals(1L, stats[1])
            assertTrue(local.flush())
            assertEquals(4L, receipts.count())
        }
    }

    @Test
    fun `a different SDK instance looks up the committed exposure without assigning again`() {
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { first ->
            first.assign("cross-instance", "checkout")
            assertTrue(first.flush())
        }
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { second ->
            assertFalse(second.trackConversion("unexposed", "checkout", "purchase"))
            assertTrue(PrismExperimentClient(second).trackIfAssigned("cross-instance", "checkout", "purchase"))
            assertTrue(second.flush())
        }
        assertEquals(1L, impressions.count())
        assertEquals(1L, conversions.count())
        assertEquals(impressions.findAll().single().id, conversions.findAll().single().impressionId)
    }

    @Test
    fun `local and legacy remote assignment select identical variants`() {
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { local ->
            PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef", evaluationMode = EvaluationMode.REMOTE)).use { remote ->
                repeat(30) { index ->
                    assertEquals(remote.assign("u-$index", "checkout").variant, local.evaluate("u-$index", "checkout").variant)
                }
            }
            assertEquals(30L, impressions.count())
            assertEquals(0, local.pendingEventCount)
        }
    }

    @Test
    fun `out of order batch and retries produce one exposure and conversion`() {
        val exposure = exposure()
        val conversion = conversion(exposure)
        assertEquals(listOf(EventStatus.ACCEPTED, EventStatus.ACCEPTED), post(listOf(conversion, exposure)).results.map { it.status })
        assertEquals(listOf(EventStatus.DUPLICATE, EventStatus.DUPLICATE), post(listOf(conversion, exposure)).results.map { it.status })
        assertEquals(1L, impressions.count())
        assertEquals(1L, conversions.count())
        assertEquals(impressions.findAll().single().id, conversions.findAll().single().impressionId)
        assertEquals(2L, receipts.count())
        assertEquals(EventStatus.REJECTED, post(listOf(exposure.copy(userId = "another"))).results.single().status)
        assertEquals(1L, impressions.count())
    }

    @Test
    fun `conversion arriving first retries without manufacturing exposure and rejects wrong attribution`() {
        val exposure = exposure()
        val conversion = conversion(exposure)
        assertEquals(EventStatus.RETRY, post(listOf(conversion)).results.single().status)
        assertEquals(0L, impressions.count())
        assertEquals(0L, receipts.count())
        post(listOf(exposure))
        assertEquals(EventStatus.REJECTED, post(listOf(conversion.copy(userId = "U"))).results.single().status)
        assertEquals(EventStatus.REJECTED, post(listOf(conversion.copy(variant = "Z"))).results.single().status)
        assertEquals(EventStatus.REJECTED, post(listOf(conversion.copy(configVersion = "b".repeat(64)))).results.single().status)
        assertEquals(EventStatus.ACCEPTED, post(listOf(conversion)).results.single().status)
    }

    @Test
    fun `concurrent duplicate delivery commits a single global receipt and log`() {
        val exposure = exposure()
        val pool = Executors.newFixedThreadPool(6)
        val ready = CountDownLatch(6)
        try {
            val futures = (1..6).map { pool.submit<EventStatus> {
                ready.countDown(); check(ready.await(5, TimeUnit.SECONDS))
                post(listOf(exposure)).results.single().status
            } }
            val statuses = futures.map { it.get(15, TimeUnit.SECONDS) }
            assertEquals(1, statuses.count { it == EventStatus.ACCEPTED })
            assertEquals(5, statuses.count { it == EventStatus.DUPLICATE })
            assertEquals(1L, impressions.count())
            assertEquals(1L, receipts.count())
        } finally { pool.shutdownNow() }
    }

    @Test
    fun `invalid historical experiments are quarantined while healthy config updates continue`() {
        val invalid = experiments.save(ExperimentEntity(key = "invalid", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "B", weight = 50))
            addVariant(VariantEntity(name = "B", weight = 50))
        })
        val response = getConfig()
        assertEquals(listOf("checkout"), mapper.readValue<ConfigResponse>(response.body()).experiments.map { it.key })
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { client ->
            assertNotNull(client.evaluate("u", "checkout").variant)
            assertNull(client.evaluate("u", "invalid").variant)
            val healthy = experiments.findByKey("checkout")!!
            healthy.status = ExperimentStatus.PAUSED
            experiments.save(healthy)
            assertTrue(client.refreshConfig())
            assertNull(client.evaluate("u", "checkout").variant)
            invalid.variants[1].name = "C"
            experiments.save(invalid)
            assertTrue(client.refreshConfig())
            assertNotNull(client.evaluate("u", "invalid").variant)
        }
    }

    @Test
    fun `cross instance lookup uses occurrence time and deterministic ties despite delayed batches`() {
        val older = exposure(variant = "A").copy(timestamp = "2026-09-13T00:00:00.100000Z")
        val newer = exposure(variant = "Z").copy(timestamp = "2026-09-13T00:00:00.900000Z")
        assertEquals(EventStatus.ACCEPTED, post(listOf(newer)).results.single().status)
        assertEquals(EventStatus.ACCEPTED, post(listOf(older)).results.single().status)
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { client ->
            assertTrue(client.trackConversion("u", "checkout", "purchase"))
            assertTrue(client.flush())
            assertEquals(newer.eventId, impressions.findById(conversions.findAll().single().impressionId!!).orElseThrow().eventId)
        }
        val withoutOrder = HttpRequest.newBuilder(URI.create("$baseUrl/v1/assignments?userId=u&experimentKey=checkout"))
            .header("X-Prism-Api-Key", "prism-test-api-key-0123456789abcdef").GET().build()
        assertEquals(400, http.send(withoutOrder, HttpResponse.BodyHandlers.ofString()).statusCode())
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef", evaluationMode = EvaluationMode.REMOTE)).use { client ->
            assertEquals("A", client.getAssignment("u", "checkout").variant)
        }
        val tieHigh = exposure(user = "tie", variant = "Z", id = "ffffffff-ffff-ffff-ffff-ffffffffffff")
            .copy(timestamp = "2026-09-13T00:00:01.123456Z")
        val tieLow = tieHigh.copy(eventId = "00000000-0000-0000-0000-000000000001", variant = "A")
        post(listOf(tieHigh, tieLow))
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef")).use { client ->
            assertEquals(tieHigh.eventId, client.getAssignment("tie", "checkout").exposureEventId)
        }
    }

    @Test
    fun `explicit SDK exposure reference crosses instances before the exposure is delivered`() {
        PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef", eventFlushInterval = Duration.ofHours(1))).use { source ->
            PrismClient(baseUrl, options = PrismClientOptions(apiKey = "prism-test-api-key-0123456789abcdef", eventFlushInterval = Duration.ofHours(1))).use { destination ->
                val assignment = source.assign("handoff", "checkout")
                assertNotNull(assignment.exposureEventId)
                assertTrue(destination.trackConversion(assignment, "purchase"))
                assertFalse(destination.flush())
                assertEquals(1, destination.pendingEventCount)
                assertEquals(0L, receipts.count())
                assertTrue(source.flush())
                assertTrue(destination.flush())
                assertEquals(assignment.exposureEventId, impressions.findAll().single().eventId)
                assertEquals(impressions.findAll().single().id, conversions.findAll().single().impressionId)
                assertEquals(2L, receipts.count())
            }
        }
    }

    @Test
    fun `a conversion cannot permanently retry a reference that is already a conversion`() {
        val exposure = exposure()
        val conversion = conversion(exposure)
        assertTrue(post(listOf(exposure, conversion)).results.all { it.status == EventStatus.ACCEPTED })
        val invalid = conversion.copy(eventId = UUID.randomUUID().toString(), exposureEventId = conversion.eventId)
        assertEquals(EventStatus.REJECTED, post(listOf(invalid)).results.single().status)
        assertEquals(2L, receipts.count())
    }

    @Test
    fun `invalid events are rejected individually without suppressing valid siblings`() {
        val good = exposure()
        val bad = exposure().copy(timestamp = "not-a-time")
        val unknown = exposure().copy(experimentKey = "unknown")
        assertEquals(listOf(EventStatus.REJECTED, EventStatus.ACCEPTED, EventStatus.REJECTED),
            post(listOf(bad, good, unknown)).results.map { it.status })
        assertEquals(1L, impressions.count())
        assertEquals(1L, receipts.count())
    }
}
