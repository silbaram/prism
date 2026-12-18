package io.github.silbaram.prism.admin

import com.fasterxml.jackson.databind.ObjectMapper
import io.github.silbaram.prism.api.qa.QaPreviewService
import io.github.silbaram.prism.common.rest.dto.qa.QaConversionRequest
import io.github.silbaram.prism.common.rest.dto.qa.QaPreviewRequest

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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import io.github.silbaram.prism.admin.service.GuardrailRuleInput
import io.github.silbaram.prism.admin.service.GuardrailService
import io.github.silbaram.prism.admin.service.GuardrailWebhook
import io.github.silbaram.prism.admin.service.GuardrailNotifications
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.AnalysisPlanInput
import io.github.silbaram.prism.admin.service.AnalysisPlanService
import io.github.silbaram.prism.admin.service.AnalyticsService
import io.github.silbaram.prism.admin.service.EventCatalogService
import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.admin.service.FunnelAnalysisService
import io.github.silbaram.prism.admin.service.FunnelQuery
import io.github.silbaram.prism.admin.service.QaAssignmentInput
import io.github.silbaram.prism.admin.service.QaAssignmentService
import io.github.silbaram.prism.admin.service.QaAssignmentState
import io.github.silbaram.prism.admin.service.SessionFlowKind
import io.github.silbaram.prism.admin.service.SessionJourneyQuery
import io.github.silbaram.prism.admin.service.SessionJourneyService
import io.github.silbaram.prism.admin.service.dto.*
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.*

@Import(QaPreviewService::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "prism.admin.username=admin", "prism.schedule.enabled=false",
    "prism.admin.password-hash=\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS",
    "prism.admin.viewer-username=viewer",
    "prism.admin.viewer-password-hash=\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS",
    "spring.datasource.url=jdbc:h2:mem:adminmetrics;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
    "spring.jpa.properties.hibernate.show_sql=false", "server.forward-headers-strategy=framework"
])
class AdminMetricsIntegrationTest {
    @Autowired lateinit var experiments: ExperimentRepository
    @Autowired lateinit var impressions: ImpressionLogRepository
    @Autowired lateinit var conversions: ConversionLogRepository
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var buildInfo: org.springframework.boot.info.BuildProperties
    @Autowired lateinit var changes: ExperimentChangeRepository
    @Autowired lateinit var service: ExperimentService
    @Autowired lateinit var businessMetrics: io.github.silbaram.prism.admin.service.BusinessMetricsService
    @Autowired lateinit var plans: AnalysisPlanService
    @Autowired lateinit var funnels: FunnelAnalysisService
    @Autowired lateinit var analytics: AnalyticsService
    @Autowired lateinit var catalog: EventCatalogService
    @Autowired lateinit var definitions: EventDefinitionRepository
    @Autowired lateinit var transactions: PlatformTransactionManager
    @Autowired lateinit var dataSource: javax.sql.DataSource
    @Autowired lateinit var policies: PopulationPolicyRepository
    @Autowired lateinit var layers: ExperimentLayerRepository
    @Autowired lateinit var populationExposures: PopulationExposureRepository
    @Autowired lateinit var populationConversions: PopulationConversionRepository
    @Autowired lateinit var targetingAttributes: TargetingAttributeRepository
    @Autowired lateinit var qaAssignments: QaAssignmentRepository
    @Autowired lateinit var qaExposures: QaExposureRepository
    @Autowired lateinit var qaService: QaAssignmentService
    @Autowired lateinit var qaPreview: QaPreviewService
    @Autowired lateinit var pageViews: PageViewRepository
    @Autowired lateinit var sessionJourneys: SessionJourneyService
    @Autowired lateinit var guardrails: GuardrailService
    @Autowired lateinit var guardrailRules: GuardrailRuleRepository
    @Autowired lateinit var guardrailAlerts: GuardrailAlertRepository
    @Autowired lateinit var qualityAlerts: QualityAlertRepository
    @Autowired lateinit var quality: io.github.silbaram.prism.admin.service.DataQualityService
    @Autowired lateinit var inbox: PipelineInboxRepository
    @Autowired lateinit var features: FeatureDefinitionService
    private val http = HttpClient.newBuilder().cookieHandler(java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)).build()
    private fun uri(path: String) = URI.create("http://localhost:${environment.getProperty("local.server.port")}$path")
    private fun get(path: String): String {
        val response = http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        return response.body()
    }
    private fun csrf(html: String): String = Regex("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private fun launchVersion(html: String) = Regex("""name="launchVersion"[^>]*value="([a-f0-9]+)"""").find(html)!!.groupValues[1]
    private fun editVersion(html: String) = Regex("""name="editVersion"[^>]*value="([0-9]+)"""").find(html)!!.groupValues[1]
    private fun endConfirmation(path: String) = mapOf("confirmed" to "true", "editVersion" to editVersion(get(path)))
    private fun post(path: String, values: Map<String, String>, accept: String = "text/html"): HttpResponse<String> {
        val route = path.substringBefore('?')
        val editing = Regex("/admin/experiments/[0-9]+").matches(route)
        val form = get(if (editing) "$route/edit" else "/admin/experiments/new")
        val fields = if (editing) mapOf("editVersion" to editVersion(form)) + values else values
        return postRaw(http, path, fields + ("_csrf" to csrf(form)), accept)
    }
    private fun postRaw(client: HttpClient, path: String, values: Map<String, String>, accept: String = "text/html"): HttpResponse<String> {
        val form = values.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8)
        }
        return client.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", accept)
            .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString())
    }
    @BeforeEach
    fun clean() {
        targetingAttributes.deleteAll()
        definitions.deleteAll()
        pageViews.deleteAllInBatch()
        org.springframework.jdbc.core.JdbcTemplate(dataSource).update("DELETE FROM revenue_refund")
        conversions.deleteAll(); impressions.deleteAll(); experiments.deleteAll(); changes.deleteAll()
        populationConversions.deleteAll(); populationExposures.deleteAll(); layers.deleteAll()
        policies.save(PopulationPolicyEntity())
        val loginPage = http.send(HttpRequest.newBuilder(uri("/login")).GET().build(), HttpResponse.BodyHandlers.ofString())
        val login = postRaw(http, "/login", mapOf("username" to "admin", "password" to "prism-test-password", "_csrf" to csrf(loginPage.body())))
        assertEquals(302, login.statusCode(), login.body())
        assertFalse(login.headers().firstValue("Location").orElse("").contains("error"))
    }

    private fun qaExperiment(key: String) = service.createExperiment(ExperimentCreateDto(key, "", "purchase",
        listOf(VariantDto("A", 100), VariantDto("B", 0))))

    @Test
    fun `admin registers changes and removes an exact QA user without writing experiment events`() {
        val id = qaExperiment("qa-checkout").id!!
        val path = "/admin/experiments/$id/qa"
        val userId = " QA <팀> "
        val expiry = LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(0)
        val fields = mapOf("userId" to userId, "variant" to "B", "expiresAt" to expiry.toString())
        assertTrue(get("/admin/experiments/$id").contains("QA 배정"))
        assertTrue(get(path).contains("QA 배정 등록"))
        assertEquals(403, postRaw(http, path, fields).statusCode())

        val invalid = post(path, fields + ("variant" to "missing"))
        assertEquals(400, invalid.statusCode(), invalid.body())
        assertTrue(invalid.body().contains("현재 실험의 변형을 선택하세요."))
        assertTrue(invalid.body().contains("QA &lt;팀&gt;"))
        assertEquals(400, post(path, fields + ("expiresAt" to expiry.minusDays(2).toString())).statusCode())

        assertEquals(302, post(path, fields).statusCode())
        val saved = qaAssignments.findByExperimentIdAndUserId(id, userId)!!
        assertEquals("B", saved.variant)
        assertEquals(expiry, saved.expiresAt)
        assertNull(qaAssignments.findByExperimentIdAndUserId(id, userId.trim()))
        assertTrue(get(path).contains("QA &lt;팀&gt;"))
        assertEquals(400, post(path, fields).statusCode())

        val editPath = "$path/${saved.id}"
        val edit = get("$editPath/edit")
        assertTrue(edit.contains("QA 배정 수정"))
        assertTrue(Regex("""value="B"\s+selected="selected"""").containsMatchIn(edit), edit)
        val updated = post(editPath, fields + mapOf("variant" to "A", "version" to saved.version.toString()))
        assertEquals(302, updated.statusCode(), updated.body())
        assertEquals("A", qaAssignments.findById(saved.id!!).orElseThrow().variant)
        assertEquals(409, post("$editPath/remove", mapOf("version" to saved.version.toString())).statusCode())
        val current = qaAssignments.findById(saved.id!!).orElseThrow()
        assertEquals(302, post("$editPath/remove", mapOf("version" to current.version.toString())).statusCode())
        assertFalse(qaAssignments.existsById(saved.id!!))
        assertEquals(0L, impressions.count())
        assertEquals(0L, conversions.count())
    }

    @Test
    fun `QA assignment form preserves control characters through a JSON string`() {
        val id = qaExperiment("qa-exact-line-endings").id!!
        val path = "/admin/experiments/$id/qa"
        val expiry = LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(123_000_000)
        val userId = "\nqa\r\nsecond\rlast"
        val fields = mapOf("userId" to userId, "variant" to "A", "expiresAt" to expiry.toString())
        val rejected = post(path, fields)
        assertEquals(400, rejected.statusCode(), rejected.body())
        assertTrue(rejected.body().contains("JSON 문자열 형식으로 입력하세요"))
        assertEquals(0L, qaAssignments.count())

        val jsonFields = fields + ("userIdFormat" to "JSON")
        assertEquals(400, post(path, jsonFields + ("userId" to "123")).statusCode())
        assertEquals(400, post(path, jsonFields + ("userId" to "\"qa\" \"extra\"")).statusCode())
        val encodedId = ObjectMapper().writeValueAsString(userId)
        assertEquals(302, post(path, jsonFields + ("userId" to encodedId)).statusCode())
        val saved = qaAssignments.findByExperimentIdAndUserId(id, userId)!!
        assertEquals(expiry, saved.expiresAt)

        val editPath = "$path/${saved.id}"
        val edit = get("$editPath/edit")
        assertTrue(Regex("""value="JSON"\s+selected="selected"""").containsMatchIn(edit), edit)
        assertTrue(edit.contains("""\nqa\r\nsecond\rlast"""), edit)
        val newExpiry = expiry.plusDays(1).withNano(0)
        val updated = post(editPath, jsonFields + mapOf("userId" to encodedId, "variant" to "B",
            "version" to saved.version.toString(), "expiresAt" to newExpiry.toString()))
        assertEquals(302, updated.statusCode(), updated.body())
        val current = qaAssignments.findById(saved.id!!).orElseThrow()
        assertEquals(userId, current.userId)
        assertEquals("B", current.variant)
        assertEquals(newExpiry, current.expiresAt)
    }

    @Test
    fun `QA assignment rejects unpaired surrogates before creating or changing a user ID`() {
        val id = qaExperiment("qa-valid-unicode").id!!
        val path = "/admin/experiments/$id/qa"
        val expiresAt = LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(0)
        val fields = mapOf("userIdFormat" to "JSON", "variant" to "A", "expiresAt" to expiresAt.toString())

        for (invalidId in listOf(""""qa-\uD800"""", """"qa-\uDC00"""")) {
            val rejected = post(path, fields + ("userId" to invalidId))
            assertEquals(400, rejected.statusCode(), rejected.body())
            assertTrue(rejected.body().contains("사용자 ID에 저장할 수 없는 유니코드 문자가 있습니다."))
        }
        assertEquals(0L, qaAssignments.count())

        val userId = "qa-😀"
        assertEquals(302, post(path, fields + ("userId" to """"qa-\uD83D\uDE00"""")).statusCode())
        val saved = qaAssignments.findByExperimentIdAndUserId(id, userId)!!
        val changed = post("$path/${saved.id}", fields + mapOf("userId" to """"changed-\uD800"""",
            "variant" to "B", "version" to saved.version.toString()))
        assertEquals(400, changed.statusCode(), changed.body())
        assertTrue(changed.body().contains("사용자 ID에 저장할 수 없는 유니코드 문자가 있습니다."))
        val current = qaAssignments.findById(saved.id!!).orElseThrow()
        assertEquals(userId, current.userId)
        assertEquals("A", current.variant)
        assertEquals(saved.version, current.version)
    }

    @Test
    fun `QA assignment status follows expiry and draft variant changes`() {
        val id = qaExperiment("qa-state").id!!
        val expiry = LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(0)
        qaService.create(id, QaAssignmentInput("Team", "B", expiry))
        qaService.create(id, QaAssignmentInput("team", "A", expiry))
        assertEquals(listOf(QaAssignmentState.AVAILABLE, QaAssignmentState.AVAILABLE),
            qaService.list(id, null, expiry.minusNanos(1)).rows.map { it.state })
        assertTrue(qaService.list(id, null, expiry).rows.all { it.state == QaAssignmentState.EXPIRED })

        service.updateExperiment(id, experiments.findById(id).orElseThrow().editVersion, ExperimentUpdateDto("qa-state", "", "purchase", ExperimentStatus.DRAFT,
            listOf(VariantDto("A", 100), VariantDto("C", 0))))
        val rows = qaService.list(id, null, expiry.minusSeconds(1)).rows
        assertEquals(QaAssignmentState.REMOVED_VARIANT, rows.first { it.assignment.userId == "Team" }.state)
        assertEquals(QaAssignmentState.AVAILABLE, rows.first { it.assignment.userId == "team" }.state)
        assertTrue(get("/admin/experiments/$id/qa").contains("변형 없음"))
        service.deleteExperiment(id)
        assertEquals(0L, qaAssignments.count())
    }

    @Test
    fun `viewer cannot read or mutate QA assignments and an assignment is scoped to one experiment`() {
        val id = qaExperiment("qa-private").id!!
        val otherId = qaExperiment("qa-other").id!!
        val expiry = LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(0)
        qaService.create(id, QaAssignmentInput("qa-admin-only", "A", expiry))
        val assignment = qaAssignments.findByExperimentIdAndUserId(id, "qa-admin-only")!!
        val target = "/admin/experiments/$id/qa"
        assertEquals(404, post("/admin/experiments/$otherId/qa/${assignment.id}/remove",
            mapOf("version" to assignment.version.toString())).statusCode())
        HttpClient.newBuilder().cookieHandler(java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)).build().use { viewer ->
            fun read(path: String) = viewer.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(302, postRaw(viewer, "/login", mapOf("username" to "viewer", "password" to "prism-test-password",
                "_csrf" to csrf(read("/login").body()))).statusCode())
            val detail = read("/admin/experiments/$id").body()
            assertFalse(detail.contains("QA 배정"))
            assertFalse(detail.contains("qa-admin-only"))
            assertFalse(detail.contains("주문·환불 원장 대조"))
            assertEquals(403, read("/admin/experiments/$id/ledger").statusCode())
            assertEquals(403, postRaw(viewer, "/admin/experiments/$id/ledger/1/apply",
                mapOf("confirmed" to "true", "_csrf" to csrf(detail))).statusCode())
            assertEquals(403, read(target).statusCode())
            assertEquals(403, read("$target/${assignment.id}/edit").statusCode())
            assertEquals(403, postRaw(viewer, "$target/${assignment.id}/remove",
                mapOf("version" to assignment.version.toString(), "_csrf" to csrf(detail))).statusCode())
        }
        assertTrue(qaAssignments.existsById(assignment.id!!))
    }

    @Test
    fun `experiment list renders its content for both empty and populated databases`() {
        val empty = get("/admin/experiments")
        assertTrue(empty.contains("<h2>실험 목록</h2>"))
        assertTrue(empty.contains("실험 Key 검색"))
        assertTrue(empty.contains("새 실험 만들기"))
        assertTrue(empty.contains("생성된 실험이 없습니다."))
        funnelExperiment("preview-render-check")
        val populated = get("/admin/experiments")
        assertTrue(populated.contains("<h2>실험 목록</h2>"))
        assertTrue(populated.contains("preview-render-check"))
        assertTrue(populated.contains("상세/통계"))
        assertFalse(populated.contains("생성된 실험이 없습니다."))
    }

    @Test
    fun `experiment overview counts all statuses while the table honors its filter`() {
        experiments.saveAll(listOf(
            ExperimentEntity(key = "overview-active", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase"),
            ExperimentEntity(key = "overview-active-two", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase"),
            ExperimentEntity(key = "overview-ended", description = "", status = ExperimentStatus.ENDED, goalEventName = "purchase"),
            ExperimentEntity(key = "overview-draft", description = "", status = ExperimentStatus.DRAFT, goalEventName = "purchase")
        ))
        val page = get("/admin/experiments?status=ACTIVE&size=1")
        for ((status, count) in mapOf("total" to 4, "active" to 2, "draft" to 1, "ended" to 1)) {
            assertTrue(Regex("""prism-metric-$status\b[\s\S]*?<strong>$count</strong>""").containsMatchIn(page))
        }
        assertFalse(page.contains("overview-ended"))
        assertFalse(page.contains("overview-draft"))
        assertTrue(page.contains("status=ACTIVE"))
        assertTrue(page.contains("page=1"))
        assertTrue(get("/admin/experiments?status=PAUSED").contains("조건에 맞는 실험이 없습니다."))
    }

    @Test
    fun `experiment detail and edit preserve the filtered list location`() {
        val matching = experiments.saveAll(listOf(
            ExperimentEntity(key = "review+&-first", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase"),
            ExperimentEntity(key = "review+&-second", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase")
        ))
        val list = "/admin/experiments?page=1&size=1&keyword=review%2B%26&status=ACTIVE"
        val html = get(list)
        val link = Regex("""href="(/admin/experiments/[0-9]+\?listPage=[^"]+)"""").find(html)!!.groupValues[1]
        val detail = link.replace("&amp;", "&")
        assertTrue(matching.any { detail.startsWith("/admin/experiments/${it.id}?") })
        assertTrue(detail.endsWith("listPage=1&listSize=1&listKeyword=review%2B%26&listStatus=ACTIVE"))
        val edit = detail.substringBefore('?') + "/edit?" + detail.substringAfter('?')
        val returnLink = "href=\"${list.replace("&", "&amp;")}\""
        assertTrue(get(detail).contains(returnLink))
        assertTrue(get(edit).contains(returnLink))
        val invalid = post(detail, mapOf("trafficAllocation" to "text"))
        assertEquals(400, invalid.statusCode())
        assertTrue(invalid.body().contains(returnLink))

        val endPath = detail.substringBefore('?') + "/end"
        val ended = post(endPath, endConfirmation(endPath))
        assertEquals(302, ended.statusCode())
        val outdatedPage = http.send(HttpRequest.newBuilder(uri(list)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(302, outdatedPage.statusCode())
        assertEquals("size=1&keyword=review%2B%26&status=ACTIVE",
            URI.create(outdatedPage.headers().firstValue("Location").orElseThrow()).rawQuery)
    }

    @Test
    fun `catalog joins planned configured and attributed events without counting invalid logs`() {
        catalog.register("planned", "before implementation")
        val experiment = experiments.save(ExperimentEntity(key = "catalog", description = "", goalEventName = "goal",
            guardrailEventNames = mutableSetOf("failure")))
        val other = funnelExperiment("catalog-other")
        funnelEvent(experiment, "u", "observed", funnelStart)
        funnelEvent(experiment, "u", "observed", funnelStart.plusHours(1))
        funnelEvent(other, "u", "observed", funnelStart.plusHours(2))
        conversions.save(ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "orphan",
            impressionId = impressions.findFirstByUserIdAndExperimentKeyOrderByIdDesc("u", experiment.key)!!.id!!,
            eventName = "invalid", timestamp = funnelStart))
        val items = catalog.catalog("").items.associateBy { it.name }
        assertEquals(setOf("planned", "goal", "failure", "purchase", "observed"), items.keys)
        assertTrue(items.getValue("planned").registered)
        assertEquals("before implementation", items.getValue("planned").description)
        assertEquals(0L, items.getValue("planned").events)
        assertNull(items.getValue("planned").lastOccurredAt)
        val observed = items.getValue("observed")
        assertFalse(observed.registered)
        assertEquals(3L, observed.events)
        assertEquals(2L, observed.experiments)
        assertEquals(funnelStart.plusHours(2), observed.lastOccurredAt)
        catalog.register("observed", "now documented")
        assertEquals(3L, catalog.catalog("observed").items.single().events)
        assertTrue(get("/admin/events").contains("now documented"))
    }

    @Test
    fun `catalog search treats wildcards literally preserves identities and bounds suggestions`() {
        listOf("Cart", "cart", "cart ", "a%b", "a_b", "a!b").forEach { catalog.register(it, "") }
        assertEquals(listOf("Cart", "cart", "cart "), catalog.suggestions("").names.filter { it.startsWith("cart", true) })
        for (literal in listOf("%", "_", "!")) {
            assertEquals(listOf("a${literal}b"), catalog.suggestions(literal).names)
        }
        assertEquals(listOf("cart "), catalog.suggestions("cart ").names)
        definitions.saveAll((0..104).map { EventDefinitionEntity(name = "bounded-${it.toString().padStart(3, '0')}") })
        val result = catalog.suggestions("bounded-")
        assertEquals(100, result.names.size)
        assertTrue(result.truncated)
        assertEquals("bounded-099", result.names.last())
        assertEquals(listOf("bounded-104"), catalog.suggestions("bounded-104").names)
        assertTrue(get("/admin/events/suggestions?q=cart").contains("cart "))
        assertTrue(get("/admin/events?q=bounded-").contains("최대 100개"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["registered", "goal", "guardrail", "observed"])
    fun `exact catalog matches remain discoverable after the substring result limit`(source: String) {
        val exact = "purchase_%! "
        val names = (0..104).map { "a${it.toString().padStart(3, '0')}-$exact" } + exact
        when (source) {
            "registered" -> definitions.saveAll(names.map { EventDefinitionEntity(name = it, description = "registration") })
            "goal" -> experiments.saveAll(names.mapIndexed { index, name ->
                ExperimentEntity(key = "goal-$index", description = "", goalEventName = name)
            })
            "guardrail" -> experiments.saveAll(names.mapIndexed { index, name ->
                ExperimentEntity(key = "guardrail-$index", description = "", guardrailEventNames = mutableSetOf(name), goalEventName = "purchase")
            })
            "observed" -> {
                val experiment = funnelExperiment()
                names.forEach { funnelEvent(experiment, "u", it, funnelStart) }
            }
        }
        val matches = catalog.suggestions(exact)
        assertTrue(matches.truncated)
        assertEquals(100, matches.names.size)
        assertEquals(exact, matches.names.first())
        assertEquals(exact, catalog.catalog(exact).items.first().name)
    }

    @Test
    fun `catalog registration redirects to the exact new event instead of the first hundred entries`() {
        definitions.saveAll((0..104).map { EventDefinitionEntity(name = "a-$it") })
        val name = "z-purchase 한글 +?&#/%! "
        val created = post("/admin/events", mapOf("name" to name))
        assertEquals(302, created.statusCode())
        val location = URI.create(created.headers().firstValue("Location").orElseThrow())
        assertNotNull(location.rawQuery)
        assertEquals("q=$name", java.net.URLDecoder.decode(location.rawQuery, StandardCharsets.UTF_8))
        assertTrue(get(location.rawPath + "?" + location.rawQuery).contains("z-purchase 한글"))
    }

    @Test
    fun `catalog navigation and suggestions retain the proxy context path`() {
        val experiment = funnelExperiment()
        for (path in listOf("/admin/events", "/admin/experiments/${experiment.id}/integration", "/admin/experiments/new")) {
            val response = http.send(HttpRequest.newBuilder(uri(path)).header("X-Forwarded-Prefix", "/prism").GET().build(),
                HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode(), response.body())
            assertTrue(response.body().contains("href=\"/prism/admin/events\""), response.body())
            assertFalse(response.body().contains("href=\"/admin/events\""), response.body())
            if (path != "/admin/events") {
                assertTrue(response.body().contains("data-suggestions-url=\"/prism/admin/events/suggestions\""))
            }
        }
    }

    @Test
    fun `manual frontend brief works without AI and all actions require csrf and a current version`() {
        val experiment = funnelExperiment()
        val guide = "/admin/experiments/${experiment.id}/integration"
        val page = get(guide)
        assertTrue(page.contains("id=\"brief-framework\""))
        assertFalse(page.contains("id=\"brief-suggest\""))
        assertFalse(page.contains("id=\"brief-ai-review\""))
        val check = "$guide/brief-version"
        val revision = mapOf("editVersion" to experiment.editVersion.toString())
        assertTrue(page.contains("data-version-url=\"$check\""))
        assertEquals(403, postRaw(http, check, revision).statusCode())
        assertEquals(204, post(check, revision).statusCode())
        assertEquals(400, post(check, emptyMap()).statusCode())
        val path = "$guide/ui-suggestions"
        val fields = mapOf("screen" to "주문", "intent" to "금액 강조", "editVersion" to experiment.editVersion.toString())
        assertEquals(403, postRaw(http, path, fields).statusCode())
        assertEquals(409, post(path, fields + ("editVersion" to "-1")).statusCode())
        assertEquals(400, post(path, fields + ("screen" to " ")).statusCode())
        assertEquals(503, post(path, fields, "application/json").statusCode())
        val review = "$guide/brief-review"
        val draft = fields + ("displays" to """["기존, 상세","요약"]""")
        assertEquals(403, postRaw(http, review, draft).statusCode())
        assertEquals(409, post(review, draft + ("editVersion" to "-1")).statusCode())
        assertEquals(400, post(review, draft + ("displays" to "[]")).statusCode())
        assertEquals(503, post(review, draft, "application/json").statusCode())

        experiment.goalEventName = "paid"
        val changed = experiments.saveAndFlush(experiment)
        assertEquals(409, post(check, revision).statusCode())
        assertEquals(409, post(review, draft).statusCode())
        assertEquals(409, post(path, fields).statusCode())
        assertEquals(204, post(check, mapOf("editVersion" to changed.editVersion.toString())).statusCode())
    }

    @Test
    fun `manual implementation progress is shared versioned and reset by definition edits`() {
        val experiment = qaExperiment("implementation-checks")
        val id = requireNotNull(experiment.id)
        val guide = "/admin/experiments/$id/integration"
        val save = "$guide/checklist"
        val page = "$guide?checklist=true"
        val version = experiment.editVersion
        val form = mapOf("editVersion" to "$version", "checkVersion" to "-1",
            "implemented" to "true", "fallbackVerified" to "true")
        assertFalse(get(guide).contains("id=\"implementation-checklist\""))
        val initial = get(page)
        assertTrue(initial.contains("0/3개 확인"))
        assertFalse(initial.contains("data-implementation-qa=\"B\""))
        assertEquals(403, postRaw(http, save, form).statusCode())
        assertEquals(302, post(save, form).statusCode())
        assertEquals(409, post(save, form).statusCode())
        val checked = get(page)
        assertTrue(checked.contains("2/3개 확인"))
        assertTrue(checked.contains("마지막 저장 · admin"))
        assertEquals(version, service.getExperimentById(id).editVersion)
        val partial = form + ("checkVersion" to "0") - "fallbackVerified"
        assertEquals(302, post(save, partial).statusCode())
        assertTrue(get(page).contains("1/3개 확인"))
        assertEquals(409, post(save, partial).statusCode())

        service.updateExperiment(id, version, ExperimentUpdateDto(experiment.key, "", "paid", ExperimentStatus.DRAFT,
            listOf(VariantDto("A", 100), VariantDto("B", 0))))
        assertTrue(get(page).contains("0/3개 확인"))
        assertEquals(409, post(save, form).statusCode())
    }

    @Test
    fun `checklist and preflight require fresh QA for a different integration even when the variants have identical values`() {
        val schema = """{"layout":{"default":"standard"}}"""
        features.register("cart.summary", "Cart", schema)
        features.register("pay.summary", "Pay", schema)
        val variants = listOf(VariantDto("A", 100))
        val initial = service.createExperiment(ExperimentCreateDto("cart", "", "purchase", variants, featureKey = "cart.summary"))
        val id = requireNotNull(initial.id)
        val detail = "/admin/experiments/$id"
        val page = "$detail/integration?checklist=true"
        qaService.create(id, QaAssignmentInput("qa-user", "A", LocalDateTime.now(ZoneOffset.UTC).withNano(0).plusDays(1)))
        var definition = ExperimentUpdateDto("cart", "", "purchase", ExperimentStatus.DRAFT, variants, featureKey = "cart.summary")
        fun update(next: ExperimentUpdateDto) {
            service.updateExperiment(id, service.getExperimentById(id).editVersion, next)
            definition = next
        }
        for (next in listOf(definition.copy(key = "pay"), definition.copy(key = "pay", featureKey = "pay.summary"),
            definition.copy(key = "pay", featureKey = "pay.summary", goalEventName = "paid"))) {
            val request = QaPreviewRequest("qa-user", definition.key)
            val preview = qaPreview.preview(request)
            qaPreview.recordExposure(preview.exposure)
            qaPreview.recordConversion(QaConversionRequest(definition.key, preview.exposure.id, definition.goalEventName))
            assertTrue(get(page).contains("data-stage=\"COMPLETE\""))
            val inFlight = qaPreview.preview(request)
            update(next)
            assertTrue(get(page).contains("data-stage=\"EXPOSURE_PENDING\""))
            assertTrue(get("$detail/preflight").contains("노출 미수집"))
            assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
                qaPreview.recordExposure(inFlight.exposure)
            }
        }
    }

    @Test
    fun `checklist separates QA from live attribution and always uses this experiment goal`() {
        val key = "implementation-evidence"
        val experiment = service.createExperiment(ExperimentCreateDto(key, "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50))))
        val id = requireNotNull(experiment.id)
        val detail = "/admin/experiments/$id"
        val page = "$detail/integration?checklist=true&eventName=refund"
        val version = experiment.editVersion.toString()
        val now = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        qaService.create(id, QaAssignmentInput("qa-1", "A", now.plusDays(1)))
        val preview = qaPreview.preview(QaPreviewRequest("qa-1", key))
        qaPreview.recordExposure(preview.exposure)
        assertTrue(get(page).contains("data-stage=\"CONVERSION_PENDING\""))
        qaPreview.recordConversion(QaConversionRequest(key, preview.exposure.id, "purchase"))
        assertTrue(get(page).contains("1/4개 확인"))
        assertEquals(302, post("$detail/integration/checklist", mapOf("editVersion" to version, "checkVersion" to "-1",
            "implemented" to "true", "fallbackVerified" to "true")).statusCode())
        assertEquals(302, post("$detail/start", mapOf("editVersion" to version, "reviewed" to "true",
            "launchVersion" to launchVersion(get("$detail/preflight")))).statusCode())
        val live = get(page)
        assertTrue(live.contains("2/6개 확인"))
        assertFalse(live.contains("data-implementation-qa="))
        assertTrue(live.contains("data-implementation-live=\"B\""))
        val exposure = impressions.save(ImpressionLogEntity(experimentKey = key, userId = "user", variant = "B", timestamp = now))
        fun record(event: String, user: String, experimentKey: String = key) {
            conversions.save(ConversionLogEntity(experimentKey = experimentKey, variant = "B", userId = user, eventName = event,
                timestamp = now.plusSeconds(1), impressionId = exposure.id!!))
        }
        record("refund", "user")
        record("purchase", "wrong-user")
        record("purchase", "user", "other-checkout")
        assertTrue(get(page).contains("3/6개 확인"))
        record("purchase", "user")
        assertTrue(get(page).contains("4/6개 확인"))
    }

    @Test
    fun `integration guide renders complete copyable snippets once`() {
        val experiment = funnelExperiment()
        val html = get("/admin/experiments/${experiment.id}/integration")
        val dependency = Regex("<code[^>]*>(.*?)</code>", RegexOption.DOT_MATCHES_ALL).findAll(html)
            .map { org.springframework.web.util.HtmlUtils.htmlUnescape(it.groupValues[1]) }
            .first { it.startsWith("repositories") }
        assertEquals("""
            repositories {
                maven {
                    url = uri(providers.environmentVariable("PRISM_MAVEN_DIR").get())
                    content { includeGroup("io.github.silbaram.prism") }
                }
                mavenCentral()
            }
            dependencies {
                implementation("io.github.silbaram.prism:prism-spring-boot-starter:${buildInfo.version}")
            }
        """.trimIndent(), dependency)
        assertEquals(1, Regex("id=\"javaCode\"").findAll(html).count())
        assertEquals(1, Regex("id=\"kotlinCode\"").findAll(html).count())
    }

    @Test
    fun `catalog registration validates input escapes HTML and requires admin and CSRF`() {
        val name = "</code><script>alert('event')</script>"
        assertEquals(302, post("/admin/events", mapOf("name" to name, "description" to "<b>description</b>")).statusCode())
        val html = get("/admin/events")
        assertFalse(html.contains(name))
        assertTrue(html.contains("&lt;script&gt;"))
        assertTrue(html.contains("&lt;b&gt;description&lt;/b&gt;"))
        for (fields in listOf(mapOf("name" to name), mapOf("name" to " "), mapOf("name" to "a\nb"),
            mapOf("name" to "x".repeat(256)), mapOf("name" to "valid", "description" to "x".repeat(1001)))) {
            val response = post("/admin/events", fields)
            assertEquals(400, response.statusCode(), response.body())
            assertFalse(response.body().contains("Exception"))
        }
        assertEquals(403, postRaw(http, "/admin/events", mapOf("name" to "no-csrf")).statusCode())
        assertEquals(1L, definitions.count())
        val experiment = funnelExperiment()
        HttpClient.newBuilder().cookieHandler(java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)).build().use { viewer ->
            val login = viewer.send(HttpRequest.newBuilder(uri("/login")).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(302, postRaw(viewer, "/login", mapOf("username" to "viewer", "password" to "prism-test-password",
                "_csrf" to csrf(login.body()))).statusCode())
            for (path in listOf("/admin/events", "/admin/events/suggestions", "/admin/experiments/${experiment.id}/integration")) {
                val response = viewer.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
                assertEquals(200, response.statusCode(), response.body())
                if (path == "/admin/events") {
                    assertFalse(response.body().contains("새 이벤트 등록"))
                    assertEquals(403, postRaw(viewer, path, mapOf("name" to "forbidden", "_csrf" to csrf(response.body()))).statusCode())
                }
            }
        }
        HttpClient.newHttpClient().use { anonymous ->
            for (path in listOf("/admin/events", "/admin/events/suggestions", "/admin/experiments/${experiment.id}/integration")) {
                assertEquals(302, anonymous.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode())
            }
        }
        assertEquals(1L, definitions.count())
    }

    @Test
    fun `event CVR uses unique exposed users includes zero rows and leaves goal metrics unchanged`() {
        val experiment = service.createExperiment(ExperimentCreateDto("event-cvr", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50), VariantDto("C", 0)), guardrailEventNames = setOf("failure")))
        funnelEvent(experiment, "u", "cart", funnelStart)
        funnelEvent(experiment, "u", "cart", funnelStart.plusHours(1))
        funnelEvent(experiment, "u", "cart", funnelStart.plusHours(2))
        funnelEvent(experiment, "u", "purchase", funnelStart.plusHours(2))
        for (variant in listOf("A", "B")) impressions.save(ImpressionLogEntity(experimentKey = experiment.key,
            userId = "no-event", variant = variant, timestamp = funnelStart))
        conversions.save(ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "orphan",
            impressionId = impressions.findFirstByUserIdAndExperimentKeyOrderByIdDesc("u", experiment.key)!!.id!!,
            eventName = "cart", timestamp = funnelStart))
        val wrong = impressions.save(ImpressionLogEntity(experimentKey = "other", variant = "A", userId = "u", timestamp = funnelStart))
        conversions.save(ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "u",
            eventName = "cart", timestamp = funnelStart, impressionId = wrong.id!!))
        val rows = analytics.getEventStats(experiment.key, "cart").associateBy { it.variant }
        assertEquals(2L, rows.getValue("A").exposedUsers)
        assertEquals(1L, rows.getValue("A").users)
        assertEquals(3L, rows.getValue("A").events)
        assertEquals(1.5, rows.getValue("A").eventsPerExposedUser)
        assertEquals(50.0, rows.getValue("A").cvr)
        assertEquals(funnelStart.plusHours(2), rows.getValue("A").lastOccurredAt)
        assertEquals(0.0, rows.getValue("B").cvr)
        assertEquals(0.0, rows.getValue("B").eventsPerExposedUser)
        assertNull(rows.getValue("C").cvr)
        assertNull(rows.getValue("C").eventsPerExposedUser)
        assertTrue(rows.values.all { it.kind == "SECONDARY" })
        assertTrue(analytics.getEventStats(experiment.key).filter { it.eventName == "failure" }.all { it.events == 0L && it.kind == "GUARDRAIL" })
        assertTrue(analytics.getEventStats(experiment.key, "not-sent").all { it.events == 0L })
        assertEquals(analytics.getExperimentStats(experiment.key).stats.single { it.variant == "A" }.cvr,
            analytics.getEventStats(experiment.key, "purchase").single { it.variant == "A" }.cvr)
        val page = get("/admin/experiments/${experiment.id}/events?eventName=cart")
        assertTrue(page.contains("50.00%"))
        assertTrue(page.contains("""<td data-label="노출 사용자당 발생 횟수">1.50</td>"""))
        assertTrue(page.contains("""<td data-label="노출 사용자당 발생 횟수">0.00</td>"""))
        assertEquals("purchase", experiments.findByKey(experiment.key)!!.goalEventName)
    }

    @Test
    fun `event selections preserve exact names through create edit filter and SDK guide`() {
        val goal = " Purchase "
        val guardrail = "failure "
        val fields = mapOf("key" to "exact-names", "description" to "", "goalEventName" to goal,
            "guardrailEvents" to guardrail, "variants[0].name" to "A", "variants[0].weight" to "100")
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val experiment = service.getExperimentById(experiments.findByKey("exact-names")!!.id!!)
        assertEquals(goal, experiment.goalEventName)
        TransactionTemplate(transactions).executeWithoutResult {
            assertEquals(setOf(guardrail), service.getExperimentById(experiment.id!!).guardrailEventNames)
        }
        assertEquals(302, post("/admin/experiments/${experiment.id}", fields + ("description" to "updated")).statusCode())
        funnelEvent(experiment, "u", goal, funnelStart)
        funnelEvent(experiment, "u", "Purchase", funnelStart)
        assertEquals(1L, analytics.getEventStats(experiment.key, goal).single().events)
        assertEquals("PRIMARY", analytics.getEventStats(experiment.key, goal).single().kind)
        assertEquals("SECONDARY", analytics.getEventStats(experiment.key, "Purchase").single().kind)
        val active = fields + ("status" to "ACTIVE")
        assertEquals(302, post("/admin/experiments/${experiment.id}", active).statusCode())
        assertEquals(400, post("/admin/experiments/${experiment.id}", active + ("goalEventName" to goal.trim())).statusCode())
        assertEquals(400, post("/admin/experiments/${experiment.id}", active + ("guardrailEvents" to guardrail.trim())).statusCode())
        val guide = get("/admin/experiments/${experiment.id}/integration")
        assertTrue(guide.contains("&quot; Purchase &quot;"))
        assertTrue(guide.contains("prism-spring-boot-starter:${buildInfo.version}"))
        assertTrue(guide.contains("\${PRISM_CLIENT_API_KEY}"))
        assertTrue(guide.contains("experiments.track(exposure, &quot; Purchase &quot;)"))
        val dangerous = "</code><script>alert(\"x\")</script>\$value\\"
        val selected = get("/admin/experiments/${experiment.id}/integration?eventName=" + URLEncoder.encode(dangerous, StandardCharsets.UTF_8))
        assertFalse(selected.contains("<script>alert"))
        assertTrue(selected.contains("&lt;script&gt;"))
        assertEquals(goal, experiments.findByKey(experiment.key)!!.goalEventName)
    }

    @Test
    fun `catalog and guide reject invalid queries and use the configured goal`() {
        val experiment = experiments.save(ExperimentEntity(key = "guide-goal", description = "", goalEventName = "purchase"))
        val page = get("/admin/experiments/${experiment.id}/integration")
        assertTrue(page.contains("SDK 적용 가이드"))
        assertTrue(page.contains("id=\"javaCode\""))
        for (path in listOf("/admin/events?q=" + "x".repeat(256), "/admin/events/suggestions?q=" + "x".repeat(256),
            "/admin/experiments/${experiment.id}/integration?eventName=%20", "/admin/experiments/${experiment.id}/events?eventName=%20",
            "/admin/experiments/${experiment.id}/integration?eventName=" + "x".repeat(256))) {
            val response = http.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(400, response.statusCode(), response.body())
            assertFalse(response.body().contains("Exception"))
        }
        assertEquals(404, http.send(HttpRequest.newBuilder(uri("/admin/experiments/9223372036854775807/integration")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @Test
    fun `conversion charts and funnels use the planned control even when it is second`() {
        val experiment = funnelExperiment("planned-control")
        val id = experiment.id!!
        plans.create(id, AnalysisPlanInput("B"))
        service.startExperiment(id)
        funnelEvent(experiment, "visitor", "cart", funnelStart)
        funnelEvent(experiment, "visitor", "purchase", funnelStart.plusHours(1))
        funnelEvent(experiment, "control-user", "cart", funnelStart, "B")

        val report = funnels.report(id, funnelQuery())
        assertEquals("B", report.basis.control)
        assertTrue(report.basis.planned)
        assertEquals(0.0, report.groups.single { it.variant == "B" }.stages.last().fromFirstPercent)
        val detail = get("/admin/experiments/$id")
        val funnel = get("/admin/experiments/$id/funnel?steps=cart%0Apurchase&from=$funnelStart&until=${funnelStart.plusDays(2)}&windowHours=24")
        for (page in listOf(detail, funnel)) {
            assertTrue(page.contains("data-planned=\"true\""))
            assertEquals(listOf("false", "true"), Regex("data-control=\"(true|false)\"").findAll(page).map { it.groupValues[1] }.toList())
        }
        assertTrue(funnel.contains("data-previous=\"0.0\""))
        assertTrue(funnel.contains("data-first=\"100.0\""))
    }

    @Test
    fun `ordered funnel deduplicates users and ignores skipped and out of order stages`() {
        val experiment = funnelExperiment()
        fun event(user: String, name: String, hours: Long, variant: String = "A") =
            funnelEvent(experiment, user, name, funnelStart.plusHours(hours), variant)
        // Arrival order must not determine the funnel.
        event("complete", "purchase", 3); event("complete", "cart", 0)
        event("complete", "checkout", 1); event("complete", "cart", 2); event("complete", "checkout", 2)
        event("early", "checkout", 0); event("early", "cart", 1); event("early", "purchase", 2)
        event("boundary", "cart", 0); event("boundary", "checkout", 1); event("boundary", "purchase", 24)
        event("skip", "cart", 0); event("skip", "purchase", 1)
        event("complete-2", "cart", 0); event("complete-2", "checkout", 22); event("complete-2", "purchase", 23)
        event("other-variant", "cart", 0, "B")
        val report = funnels.report(experiment.id!!, FunnelQuery(listOf("cart", "checkout", "purchase"),
            funnelStart, funnelStart.plusDays(2), 24))
        val a = report.groups.single { it.variant == "A" }
        assertEquals("A", report.basis.control)
        assertFalse(report.basis.planned)
        assertEquals(listOf(5L, 3L, 2L), a.stages.map { it.users })
        assertEquals(60.0, a.stages[1].fromPreviousPercent)
        assertEquals(40.0, a.stages[2].fromFirstPercent)
        assertEquals(200.0 / 3, a.stages[2].fromPreviousPercent!!, 1e-9)
        assertEquals(listOf(1L, 0L, 0L), report.groups.single { it.variant == "B" }.stages.map { it.users })
    }

    @Test
    fun `funnel excludes immature cohorts even if they already completed and never restarts first step`() {
        val experiment = funnelExperiment()
        funnelEvent(experiment, "mature", "cart", funnelStart)
        funnelEvent(experiment, "mature", "purchase", funnelStart.plusHours(1))
        funnelEvent(experiment, "pending", "cart", funnelStart.plusHours(25))
        funnelEvent(experiment, "pending", "purchase", funnelStart.plusHours(26))
        funnelEvent(experiment, "repeat", "cart", funnelStart)
        funnelEvent(experiment, "repeat", "cart", funnelStart.plusHours(20))
        funnelEvent(experiment, "repeat", "purchase", funnelStart.plusHours(25))
        val report = funnels.report(experiment.id!!, funnelQuery())
        val a = report.groups.single { it.variant == "A" }
        assertEquals(listOf(2L, 1L), a.stages.map { it.users })
        assertEquals(1L, a.pendingUsers)
        val empty = report.groups.single { it.variant == "B" }
        assertTrue(empty.stages.all { it.users == 0L && it.fromFirstPercent == null })
        assertNull(empty.stages[1].fromPreviousPercent)
    }

    @Test
    fun `funnel respects half open period boundaries strict timestamps and exposure identity`() {
        val experiment = funnelExperiment()
        funnelEvent(experiment, "at-start", "cart", funnelStart)
        funnelEvent(experiment, "at-start", "purchase", funnelStart.plusNanos(1000))
        funnelEvent(experiment, "same-time", "cart", funnelStart)
        funnelEvent(experiment, "same-time", "purchase", funnelStart)
        funnelEvent(experiment, "before", "cart", funnelStart.minusNanos(1000))
        funnelEvent(experiment, "before", "purchase", funnelStart.plusHours(1))
        funnelEvent(experiment, "at-end", "cart", funnelStart.plusDays(2))
        funnelEvent(experiment, "at-end", "purchase", funnelStart.plusDays(2).plusHours(1))
        val wrong = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = "B", userId = "wrong", timestamp = funnelStart))
        conversions.save(ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "no-exposure",
            impressionId = wrong.id!!, eventName = "cart", timestamp = funnelStart))
        conversions.save(ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "wrong",
            eventName = "cart", timestamp = funnelStart, impressionId = wrong.id!!))
        val report = funnels.report(experiment.id!!, funnelQuery())
        assertEquals(listOf(2L, 1L), report.groups.single { it.variant == "A" }.stages.map { it.users })
    }

    @Test
    fun `funnel isolates experiments exact event names and user variant histories`() {
        val experiment = funnelExperiment()
        val other = funnelExperiment("other")
        funnelEvent(other, "other", "cart", funnelStart)
        funnelEvent(other, "other", "purchase", funnelStart.plusHours(1))
        funnelEvent(experiment, "shared", "cart", funnelStart, "A")
        funnelEvent(experiment, "shared", "purchase", funnelStart.plusHours(1), "B")
        funnelEvent(experiment, "case", "Cart", funnelStart)
        funnelEvent(experiment, "case", "purchase", funnelStart.plusHours(1))
        funnelEvent(experiment, "space", "cart ", funnelStart)
        val report = funnels.report(experiment.id!!, funnelQuery())
        assertEquals(listOf(1L, 0L), report.groups.single { it.variant == "A" }.stages.map { it.users })
        assertEquals(listOf(0L, 0L), report.groups.single { it.variant == "B" }.stages.map { it.users })
    }

    @Test
    fun `funnel keyset pages preserve a user spanning a page and include all later users`() {
        val experiment = funnelExperiment()
        val exposure = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = "A", userId = "000", timestamp = funnelStart))
        conversions.saveAll((0..1000).map {
            ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "000", eventName = "cart",
                timestamp = funnelStart, impressionId = exposure.id!!)
        } + ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = "000", eventName = "purchase",
            timestamp = funnelStart.plusHours(1), impressionId = exposure.id!!))
        for (i in 1..1002) {
            val user = "u-$i"
            val shown = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = "A", userId = user, timestamp = funnelStart))
            conversions.saveAll(listOf("cart", "purchase").mapIndexed { step, name ->
                ConversionLogEntity(experimentKey = experiment.key, variant = "A", userId = user, eventName = name,
                    timestamp = funnelStart.plusHours(step.toLong()), impressionId = shown.id!!)
            })
        }
        val report = funnels.report(experiment.id!!, funnelQuery())
        assertEquals(listOf(1003L, 1003L), report.groups.single { it.variant == "A" }.stages.map { it.users })
    }

    @Test
    fun `session journeys attribute acquisition and only estimate exits after the inactivity window`() {
        val until = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        val from = until.minusHours(2)
        val experiment = experiments.save(ExperimentEntity(key = "session-journeys", description = "", goalEventName = "purchase"))
        val id = requireNotNull(experiment.id)
        val session = java.util.UUID.randomUUID().toString()
        fun pages(user: String, variant: String, entries: List<Pair<LocalDateTime, String>>, source: String? = null) {
            val exposure = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = variant,
                userId = user, timestamp = from.minusDays(1)))
            pageViews.saveAll(entries.map { (at, path) ->
                PageViewEntity(impressionId = requireNotNull(exposure.id), experimentKey = experiment.key, variant = variant,
                    userId = user, sessionId = session, occurredAt = at, path = path,
                    entryPath = source?.let { "/landing" }, referrerHost = source?.let { "search.example" }, utmSource = source,
                    utmMedium = source?.let { "cpc" })
            })
        }
        pages("alice", "A", listOf(from to "/product", from.plusMinutes(10) to "/cart",
            from.plusMinutes(40) to "/cart", until.minusMinutes(30) to "/checkout"), "search")
        pages("bob", "B", listOf(until.minusMinutes(10) to "/open"))
        pages("earlier-visitor", "A", listOf(from.minusMinutes(2) to "/before", from.plusMinutes(2) to "/continued"))
        pages("outside", "B", listOf(until to "/outside"))

        val query = SessionJourneyQuery(from, until)
        val report = sessionJourneys.report(experiment.key, query)
        assertEquals(listOf("A", "B"), report.variants.map { it.variant })
        val a = report.variants.first()
        assertEquals(3, a.sessions)
        assertEquals(1, a.users)
        assertEquals(3, a.ended)
        assertEquals(1, report.variants.last().observing)
        assertTrue(report.variants.last().breakdowns.last().items.isEmpty())
        assertTrue(a.patterns.any { it.path.stops == listOf(listOf("/product"), listOf("/cart")) &&
            it.path.entry.paths == listOf("/landing") })
        assertEquals(listOf("alice"), sessionJourneys.report(experiment.key, query.copy(source = "search", exitPath = "/checkout"))
            .recent.map { it.userId })

        val endpoint = "/admin/experiments/$id/journeys/sessions?from=$from&until=$until"
        val page = get(endpoint)
        assertTrue(get("/admin/experiments/$id").contains("/journeys/sessions"))
        assertTrue(page.contains("세션 경로 분석"))
        assertTrue(page.contains("search · 매체 cpc"))
        assertTrue(page.contains("/checkout"))
        assertTrue(page.contains("이 사용자의 이벤트 여정 보기"))
        assertFalse(page.contains("/continued"))
        assertFalse(page.contains("/outside"))
        assertFalse(get("$endpoint&userId=alice").contains("bob"))
    }

    @Test
    fun `session journeys handle one visit late acquisition and simultaneous exits`() {
        val until = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        val from = until.minusHours(3)
        val experiment = experiments.save(ExperimentEntity(key = "session-journeys-edge", description = "", goalEventName = "purchase"))
        val id = requireNotNull(experiment.id)
        fun visit(user: String, variant: String, paths: List<Pair<LocalDateTime, String>>,
                  referrer: String? = null, source: String? = null, metadataStartsAt: Int = 0) {
            val exposure = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = variant,
                userId = user, timestamp = from.minusDays(1)))
            val session = java.util.UUID.randomUUID().toString()
            pageViews.saveAll(paths.mapIndexed { index, (at, path) ->
                val hasMetadata = index >= metadataStartsAt
                PageViewEntity(impressionId = requireNotNull(exposure.id), experimentKey = experiment.key,
                    variant = variant, userId = user, sessionId = session, occurredAt = at, path = path,
                    entryPath = source?.takeIf { hasMetadata }?.let { "/promo" },
                    referrerHost = referrer?.takeIf { hasMetadata }, utmSource = source?.takeIf { hasMetadata },
                    utmMedium = source?.takeIf { hasMetadata }?.let { "cpc" })
            })
        }
        visit("search-one", "A", listOf(from to "/product"), "first.example", "search")
        visit("search-two", "A", listOf(from to "/product"), "second.example", "search")
        visit("late-source", "A", listOf(from to "/product", from.plusMinutes(1) to "/cart"), "partner.example", "partner", 1)
        val tie = from.plusMinutes(3)
        visit("tie-one", "B", listOf(from to "/browse", tie to "/cart", tie to "/checkout"))
        visit("tie-two", "B", listOf(from to "/browse", tie to "/checkout", tie to "/cart"))

        val query = SessionJourneyQuery(from, until)
        val report = sessionJourneys.report(experiment.key, query)
        val a = report.variants.first()
        val b = report.variants.last()
        assertEquals(mapOf("search · 매체 cpc" to 2, "partner · 매체 cpc" to 1),
            a.breakdowns.first().items.associate { it.label to it.sessions })
        assertEquals("late-source", sessionJourneys.report(experiment.key, query.copy(source = "partner")).recent.single().userId)
        assertEquals(listOf("/promo"), report.recent.single { it.userId == "late-source" }.entry.paths)
        assertEquals("search-one", sessionJourneys.report(experiment.key, query.copy(source = "FIRST.EXAMPLE")).recent.single().userId)
        assertEquals(2, b.patterns.single().sessions)
        assertEquals(listOf(listOf("/browse"), listOf("/cart", "/checkout")), b.patterns.single().path.stops)
        assertEquals(2, b.ended)
        assertEquals("종료 후보 · /cart + /checkout", b.breakdowns.last().items.single().label)
        assertTrue(sessionJourneys.report(experiment.key, query.copy(variant = "B", exitPath = "/cart")).recent.isEmpty())
        val tiedStep = b.flow.stages.flatMap { it.nodes }.single { it.kind == SessionFlowKind.PAGE && it.note == "동일 시각" }
        assertEquals(listOf("/cart", "/checkout"), tiedStep.labels)
        assertEquals(2, tiedStep.sessions)
        val exit = b.flow.edges.single { it.from.id == tiedStep.id }
        assertEquals(SessionFlowKind.EXIT_CANDIDATES, exit.to.kind)
        assertEquals(2, exit.sessions)
        assertEquals(2, b.flow.shownSessions)
        assertEquals(setOf("tie-one", "tie-two"), tiedStep.recentVisits.map { it.userId }.toSet())
        assertEquals(tiedStep.recentVisits.map { it.id }.toSet(), b.flow.recentVisits.map { it.id }.toSet())

        val endpoint = "/admin/experiments/$id/journeys/sessions?from=$from&until=$until"
        val one = get("$endpoint&userId=search-one")
        assertTrue(one.contains("최근 세션 <small>1개"))
        assertTrue(one.contains("data-flow-variant=\"A\""))
        assertTrue(one.contains("data-flow-scale=\"1\""))
        val ambiguous = get("$endpoint&variant=B")
        assertTrue(ambiguous.contains("동일 시각"))
        assertTrue(ambiguous.contains("종료 후보"))
        assertTrue(ambiguous.contains("data-flow-kind=\"EXIT_CANDIDATES\""))
        assertTrue(ambiguous.contains("data-flow-layout=\"horizontal\""))
        assertTrue(ambiguous.contains("data-flow-orientation=\"vertical\""))
        assertTrue(ambiguous.contains("data-flow-visits=\"${tiedStep.visitIds}\""))
        assertTrue(tiedStep.recentVisits.all { ambiguous.contains("data-flow-visit=\"${it.id}\"") })
    }

    @Test
    fun `session movement rates include hidden routes and distinguish zero from no arrivals`() {
        val until = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        val from = until.minusHours(2)
        val experiment = experiments.save(ExperimentEntity(key = "session-rates", description = "", goalEventName = "purchase").apply {
            for (name in listOf("A", "B", "C", "D")) addVariant(VariantEntity(name = name, weight = 25))
        })
        fun visit(variant: String, user: String, next: String) {
            val impression = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = variant,
                userId = user, timestamp = from))
            val session = java.util.UUID.randomUUID().toString()
            pageViews.saveAll(listOf("/shop", next).mapIndexed { index, path ->
                PageViewEntity(impressionId = impression.id!!, experimentKey = experiment.key, variant = variant,
                    userId = user, sessionId = session, occurredAt = from.plusMinutes(index.toLong()), path = path)
            })
        }
        visit("A", "visitor", "/cart")
        visit("A", "visitor", "/other")
        for (path in 1..5) repeat(2) { visit("B", "visitor-$it", "/other-$path") }
        visit("B", "rare", "/cart")
        visit("C", "visitor", "/other")
        val query = SessionJourneyQuery(from, until)
        val report = sessionJourneys.report(experiment.key, query)
        assertEquals(10, report.variants.single { it.variant == "B" }.flow.shownSessions)
        val move = report.comparisons.single {
            it.edge.from.kind == SessionFlowKind.PAGE && it.edge.from.labels == listOf("/shop") &&
                it.edge.to.kind == SessionFlowKind.PAGE && it.edge.to.labels == listOf("/cart")
        }
        val bShop = report.variants.single { it.variant == "B" }.flow.stages.flatMap { it.nodes }
            .single { it.kind == SessionFlowKind.PAGE && it.labels == listOf("/shop") }
        assertEquals(11, bShop.sessions)
        assertEquals(10, bShop.shownSessions)
        assertEquals("rare", bShop.recentVisits.first().userId)
        assertEquals(listOf("rare"), move.rates.single { it.variant == "B" }.recentVisits.map { it.userId })
        assertTrue(move.rates.single { it.variant == "C" }.recentVisits.isEmpty())
        assertTrue(report.sampleVisits.any { it.userId == "rare" })
        assertEquals("A", move.reference)
        assertEquals(listOf(1 to 2, 1 to 11, 0 to 1, 0 to 0), move.rates.map { it.moved to it.reached })
        assertEquals(-40.909, move.difference(move.rates[1])!!, 0.001)
        assertEquals(0.0, move.rates[2].percent)
        assertNull(move.rates[3].percent)
        assertNull(move.difference(move.rates[3]))
    }

    @Test
    fun `page view coverage uses linked in-window exposures and preserves variants without sessions`() {
        val until = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        val from = until.minusHours(2)
        val experiment = qaExperiment("page-coverage")
        fun expose(variant: String, user: String, time: LocalDateTime) = impressions.save(
            ImpressionLogEntity(experimentKey = experiment.key, variant = variant, userId = user, timestamp = time))
        fun page(exposure: ImpressionLogEntity, at: LocalDateTime) = pageViews.save(
            PageViewEntity(impressionId = exposure.id!!, experimentKey = experiment.key, variant = exposure.variant,
                userId = exposure.userId, sessionId = java.util.UUID.randomUUID().toString(), occurredAt = at, path = "/shop"))
        val linked = expose("A", "repeat", from)
        page(linked, from.plusMinutes(1))
        page(linked, from.plusMinutes(2))
        expose("A", "repeat", from.plusMinutes(3))
        page(expose("A", "returning", from.minusDays(1)), from.plusMinutes(5))
        expose("A", "returning", from)
        page(expose("A", "after-window", from), until)
        expose("B", "no-page", from)
        expose("B", "outside", until)
        val query = SessionJourneyQuery(from, until, source = "unseen-source")
        val report = sessionJourneys.report(experiment.key, query)
        assertTrue(report.recent.isEmpty())
        val a = report.collection.getValue("A")
        assertEquals(3L, a.exposed)
        assertEquals(1L, a.linked)
        assertEquals(from.plusMinutes(5), a.lastPageAt)
        val b = report.variants.single { it.variant == "B" }
        assertEquals(0, b.sessions)
        assertEquals(0.0, report.collection.getValue("B").percent)
        assertNull(report.collection.getValue("B").lastPageAt)
        val scoped = sessionJourneys.report(experiment.key, query.copy(variant = "A", userId = "repeat"))
        assertEquals(100.0, scoped.collection.values.single().percent)
        val empty = sessionJourneys.report(experiment.key, query.copy(userId = "nobody"))
        assertTrue(empty.collection.values.all { it.percent == null })
        val html = get("/admin/experiments/${experiment.id}/journeys/sessions?from=$from&until=$until")
        assertTrue(html.contains("data-collection-variant=\"B\""))
        assertTrue(html.contains("노출 1명 · 페이지뷰 연결 0명"))
        assertTrue(html.contains("data-flow-variant=\"B\""))
        assertTrue(html.contains("이동별 진행률 비교"))
    }

    @Test
    fun `collection remains available above the session detail limit`() {
        val until = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        val from = until.minusHours(2)
        val experiment = qaExperiment("session-limit")
        val impression = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = "A",
            userId = "reader", timestamp = from))
        dataSource.connection.use { connection ->
            connection.prepareStatement("""
                INSERT INTO experiment_page_views (impression_id, experiment_key, variant, user_id, session_id, occurred_at, path)
                SELECT ?, ?, 'A', 'reader', '00000000-0000-0000-0000-000000000001', ?, '/shop' FROM SYSTEM_RANGE(1, 10000)
            """.trimIndent()).use { insert ->
                insert.setLong(1, impression.id!!)
                insert.setString(2, experiment.key)
                insert.setObject(3, from.minusMinutes(10))
                insert.executeUpdate()
            }
        }
        val query = SessionJourneyQuery(from, until)
        assertFalse(sessionJourneys.report(experiment.key, query).detailLimited)
        val time = from.plusHours(1)
        pageViews.save(PageViewEntity(impressionId = impression.id!!, experimentKey = experiment.key, variant = "A",
            userId = "reader", sessionId = java.util.UUID.randomUUID().toString(), occurredAt = time, path = "/cart"))
        val limited = sessionJourneys.report(experiment.key, query)
        assertTrue(limited.detailLimited)
        assertEquals(time, limited.collection.getValue("A").lastPageAt)
        assertEquals(100.0, limited.collection.getValue("A").percent)
        val html = get("/admin/experiments/${experiment.id}/journeys/sessions?from=$from&until=$until&source=shop")
        assertTrue(html.contains("기간을 절반으로 줄여 다시 조회"))
        assertTrue(html.contains("페이지뷰 연결 1명"))
        assertFalse(html.contains("조건에 맞는 세션이 없습니다"))
        assertEquals(1, sessionJourneys.report(experiment.key, query.copy(from = query.narrowerFrom!!)).recent.size)
    }

    @Test
    fun `session journeys show the most recent visits that passed through a node`() {
        val until = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        val from = until.minusHours(2)
        val experiment = experiments.save(ExperimentEntity(key = "session-flow-samples", description = "", goalEventName = "purchase"))
        for (index in 0..7) {
            val user = "visitor-$index"
            val exposure = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = "A",
                userId = user, timestamp = from))
            pageViews.save(PageViewEntity(impressionId = requireNotNull(exposure.id), experimentKey = experiment.key, variant = "A",
                userId = user, sessionId = java.util.UUID.randomUUID().toString(), occurredAt = from.plusMinutes(index.toLong()),
                path = if (index == 7) "/other" else "/cart"))
        }
        val flow = sessionJourneys.report(experiment.key, SessionJourneyQuery(from, until)).variants.single().flow
        val cart = flow.stages.flatMap { it.nodes }.single { it.kind == SessionFlowKind.PAGE && it.labels == listOf("/cart") }
        assertEquals(7, cart.sessions)
        assertEquals((6 downTo 2).map { "visitor-$it" }, cart.recentVisits.map { it.userId })
    }

    @Test
    fun `funnel is available over authenticated HTTP and renders ordered statistics`() {
        val experiment = funnelExperiment()
        funnelEvent(experiment, "u", "cart", funnelStart)
        funnelEvent(experiment, "u", "purchase", funnelStart.plusHours(1))
        assertTrue(get("/admin/experiments/${experiment.id}").contains("순서형 퍼널 보기"))
        assertTrue(get("/admin/experiments/${experiment.id}/funnel").contains("이벤트 순서"))
        val query = mapOf("steps" to "cart\npurchase", "from" to funnelStart.toString(),
            "until" to funnelStart.plusDays(2).toString(), "windowHours" to "24").entries.joinToString("&") {
            URLEncoder.encode(it.key, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(it.value, StandardCharsets.UTF_8)
        }
        val html = get("/admin/experiments/${experiment.id}/funnel?$query")
        assertTrue(html.contains("100.00%"))
        assertTrue(html.contains("관측 중 사용자"))
        assertFalse(html.contains("NaN"))
        val anonymous = HttpClient.newHttpClient()
        try {
            val response = anonymous.send(HttpRequest.newBuilder(uri("/admin/experiments/${experiment.id}/funnel?$query")).GET().build(),
                HttpResponse.BodyHandlers.ofString())
            assertEquals(302, response.statusCode())
            assertTrue(response.headers().firstValue("Location").orElseThrow().endsWith("/login"))
        } finally { anonymous.close() }
    }

    @Test
    fun `funnel rejects invalid step lists periods and windows over HTTP`() {
        val experiment = funnelExperiment()
        fun request(values: Map<String, String>): HttpResponse<String> {
            val query = (mapOf("steps" to "cart\npurchase", "from" to funnelStart.toString(),
                "until" to funnelStart.plusDays(2).toString(), "windowHours" to "24") + values).entries.joinToString("&") {
                URLEncoder.encode(it.key, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(it.value, StandardCharsets.UTF_8)
            }
            return http.send(HttpRequest.newBuilder(uri("/admin/experiments/${experiment.id}/funnel?$query")).GET().build(),
                HttpResponse.BodyHandlers.ofString())
        }
        for (values in listOf(mapOf("steps" to ""), mapOf("steps" to "cart"), mapOf("steps" to "cart\ncart"),
            mapOf("steps" to (1..9).joinToString("\n") { "event-$it" }), mapOf("steps" to "x".repeat(256) + "\npurchase"),
            mapOf("from" to "invalid"), mapOf("from" to ""), mapOf("from" to funnelStart.plusDays(2).toString()),
            mapOf("from" to funnelStart.minusDays(366).toString()), mapOf("until" to "2999-01-01T00:00:00"),
            mapOf("from" to "-999999999-01-01T00:00:00", "until" to "-999999999-01-02T00:00:00"),
            mapOf("from" to funnelStart.plusNanos(1).toString()),
            mapOf("windowHours" to "0"), mapOf("windowHours" to "721"), mapOf("windowHours" to "invalid"))) {
            val response = request(values)
            assertEquals(400, response.statusCode(), values.toString() + response.body())
            assertFalse(response.body().contains("Exception"))
        }
    }

    @Test
    fun `viewer can read conversion trends and funnels with escaped event names`() {
        val experiment = funnelExperiment()
        val name = "</textarea><script>alert('event')</script>"
        funnelEvent(experiment, "u", name, funnelStart)
        funnelEvent(experiment, "u", "purchase", funnelStart.plusHours(1))
        val viewer = HttpClient.newBuilder().cookieHandler(java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)).build()
        try {
            val page = viewer.send(HttpRequest.newBuilder(uri("/login")).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(302, postRaw(viewer, "/login", mapOf("username" to "viewer", "password" to "prism-test-password",
                "_csrf" to csrf(page.body()))).statusCode())
            val trends = viewer.send(HttpRequest.newBuilder(uri("/admin/experiments/${experiment.id}/conversion-trends"))
                .GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, trends.statusCode())
            assertTrue(trends.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
            val query = mapOf("steps" to "$name\npurchase", "from" to funnelStart.toString(),
                "until" to funnelStart.plusDays(2).toString(), "windowHours" to "24").entries.joinToString("&") {
                URLEncoder.encode(it.key, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(it.value, StandardCharsets.UTF_8)
            }
            val response = viewer.send(HttpRequest.newBuilder(uri("/admin/experiments/${experiment.id}/funnel?$query")).GET().build(),
                HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode(), response.body())
            assertTrue(response.body().contains("100.00%"))
            assertTrue(response.body().contains("&lt;script&gt;"))
            assertFalse(response.body().contains(name))
        } finally { viewer.close() }
    }

    @Test fun `business report separates currencies refunds cohorts and exact return days`() {
        val exp = service.createExperiment(ExperimentCreateDto("commerce", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50))))
        val id = exp.id!!
        service.startExperiment(id)
        fun customer(user: String, variant: String, at: LocalDateTime = funnelStart) =
            impressions.save(ImpressionLogEntity(experimentKey = exp.key, userId = user, variant = variant, timestamp = at))
        fun activity(owner: ImpressionLogEntity, hours: Long, amount: Long? = null,
                     refunded: Long = 0, currency: String? = if (amount == null) null else "KRW") {
            val order = conversions.save(ConversionLogEntity(experimentKey = exp.key, variant = owner.variant, userId = owner.userId,
                impressionId = owner.id!!, timestamp = owner.timestamp.plusHours(hours),
                eventName = if (amount == null) "visit" else "purchase", amountMinor = amount, currency = currency,
                refundedMinor = refunded))
            if (refunded > 0) org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
                "INSERT INTO revenue_refund(event_id, purchase_id, amount_minor, occurred_at) VALUES (?, ?, ?, ?)",
                java.util.UUID.randomUUID().toString(), order.id, refunded,
                java.sql.Timestamp.from(funnelStart.plusDays(2).toInstant(ZoneOffset.UTC)))
        }
        activity(customer("b-0", "B"), 0, 1500)
        val beforeControl = get("/admin/experiments/$id/business?activity=visit")
        assertTrue(beforeControl.contains("<span>비교 불가</span>"))
        assertFalse(beforeControl.contains("<span>기준</span>"))

        val user = customer("a", "A")
        customer("a", "A", funnelStart.plusDays(2))
        activity(user, 0, 7000, 2000)
        activity(user, 1, 1000, 1000)
        activity(user, 2, 199, currency = "USD")
        activity(user, 168, 9999, currency = "EUR")
        for (h in listOf(24L, 25L, 168L, 720L)) activity(user, h)
        val other = customer("a2", "A")
        activity(other, 48)
        // Neither a mismatched identity nor an event predating its linked exposure belongs in the cohort.
        val later = customer("a2", "A", funnelStart.plusDays(3))
        for (owner in listOf(user, later)) {
            for (name in listOf("visit", "purchase")) {
                val paid = name == "purchase"
                conversions.save(ConversionLogEntity(experimentKey = exp.key, variant = "A", userId = "a2",
                    impressionId = owner.id!!, timestamp = funnelStart.plusHours(25), eventName = name,
                    amountMinor = if (paid) 5000L else null, currency = if (paid) "KRW" else null))
            }
        }
        repeat(8) { customer("zero-$it", "A") }
        for (i in 1..9) activity(customer("b-$i", "B"), 0, 1500)
        service.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        fun report(day: Long) = businessMetrics.report(id, "visit", funnelStart.plusDays(day).toInstant(ZoneOffset.UTC))
        val early = report(1)
        assertTrue(early.retention.all { it.percent == null })
        assertTrue(early.revenue.all { it.interval == null })
        val beforeRefund = early.revenue.single { it.currency == "KRW" && it.variant == "A" }
        assertEquals(8000L, beforeRefund.net.toLong())
        assertEquals(2L, beforeRefund.orders)
        assertEquals(5000L, report(2).revenue.single { it.currency == "KRW" && it.variant == "A" }.net.toLong())
        val result = report(31)
        assertFalse(result.revenue.any { it.currency == "EUR" })
        assertEquals(listOf(1L, 1L, 1L), result.retention.filter { it.variant == "A" }.map { it.returned })
        assertTrue(result.retention.all { it.eligible == 10L })
        val a = result.revenue.single { it.currency == "KRW" && it.variant == "A" }
        assertEquals(500.0, a.arpu.toDouble())
        assertEquals(2_500_000.0, a.variance!!, 1e-7)
        val noOrders = result.revenue.single { it.currency == "USD" && it.variant == "B" }
        assertEquals(10L, noOrders.users)
        assertEquals(0.0, noOrders.variance)
        assertEquals(0, noOrders.net.signum())
        assertEquals(5000.0, a.aov!!.toDouble())
        assertEquals(8000L, a.gross.toLong())
        assertEquals(1.99, result.revenue.single { it.currency == "USD" && it.variant == "A" }.net.toDouble())
        assertNotNull(result.revenue.single { it.currency == "KRW" && it.variant == "B" }.interval)
        val html = get("/admin/experiments/$id/business?activity=visit")
        assertTrue(html.contains("<span>기준</span>"))
        assertTrue(html.contains("사용자당 순매출") && html.contains("10.00%"), html.take(300))
    }

    @Test
    fun `conversion trends distinguish exposure cohorts from the actual first conversion day`() {
        val exp = funnelExperiment("trend")
        service.startExperiment(exp.id!!)
        val detail = "/admin/experiments/${exp.id}"
        val path = "$detail/conversion-trends"
        assertEquals("[]", get(path))
        assertFalse(get(detail).contains("id=\"conversion-charts\""))
        fun see(user: String, day: Long, variant: String = "A") = impressions.save(ImpressionLogEntity(
            experimentKey = exp.key, variant = variant, userId = user, timestamp = funnelStart.plusDays(day)))
        fun goal(seen: ImpressionLogEntity, day: Long, user: String = seen.userId, variant: String = seen.variant,
                 event: String = "purchase") {
            conversions.save(ConversionLogEntity(experimentKey = exp.key, variant = variant, userId = user,
                impressionId = seen.id!!, timestamp = funnelStart.plusDays(day), eventName = event))
        }
        see("repeat-user", 0)
        val repeat = see("repeat-user", 1)
        goal(repeat, 4)
        goal(repeat, 2)
        val unconverted = see("no-goal", 0)
        goal(unconverted, 0, event = "purchase ")
        goal(repeat, 1, user = unconverted.userId)
        goal(repeat, 1, variant = "B")
        goal(see("repeat-user", 1, "B"), 0) // clock skew
        funnelEvent(funnelExperiment("unrelated"), "other-user", "purchase", funnelStart)

        val page = get(detail)
        assertTrue(page.contains("id=\"conversion-charts\""))
        assertTrue(page.contains("data-url=\"$path\""))
        assertTrue(page.contains("data-rate=\"50.0\""))
        val json = get(path)
        assertFalse(json.contains("repeat-user"))
        val data = ObjectMapper().readTree(json).associate { it["variant"].asText() to it["points"] }
        val a = data.getValue("A")
        assertEquals(listOf("2026-01-01", "2026-01-03"), a.map { it["day"].asText() })
        assertEquals(2, a[0]["exposed"].asInt())
        assertEquals(1, a[0]["cohortConverted"].asInt())
        assertEquals(0, a[0]["cumulativeConverted"].asInt())
        assertEquals(0, a[1]["exposed"].asInt())
        assertEquals(1, a[1]["cumulativeConverted"].asInt())
        val b = data.getValue("B").single()
        assertEquals("2026-01-02", b["day"].asText())
        assertEquals(1, b["cohortConverted"].asInt())
        analytics.getExperimentStats(exp.key).stats.forEach { stats ->
            val last = data.getValue(stats.variant).last()
            assertEquals(stats.impressions, last["cumulativeExposed"].asLong())
            assertEquals(stats.conversions, last["cumulativeConverted"].asLong())
        }
    }

    private val funnelStart = java.time.LocalDateTime.of(2026, 1, 1, 0, 0)
    private fun funnelQuery() = FunnelQuery(listOf("cart", "purchase"), funnelStart, funnelStart.plusDays(2), 24)
    private fun funnelExperiment(key: String = "funnel"): ExperimentEntity {
        val experiment = ExperimentEntity(key = key, description = "", goalEventName = "purchase")
        experiment.addVariant(VariantEntity(name = "A", weight = 50))
        experiment.addVariant(VariantEntity(name = "B", weight = 50))
        return experiments.save(experiment)
    }
    private fun funnelEvent(experiment: ExperimentEntity, user: String, event: String,
                            at: java.time.LocalDateTime, variant: String = "A") {
        val exposure = impressions.save(ImpressionLogEntity(experimentKey = experiment.key, variant = variant, userId = user,
            timestamp = funnelStart.minusDays(1)))
        conversions.save(ConversionLogEntity(experimentKey = experiment.key, variant = variant, userId = user, eventName = event,
            timestamp = at, impressionId = exposure.id!!))
    }

    @Test
    fun `configuration changes on separate experiments commit in audit revision order`() {
        val first = service.createExperiment(ExperimentCreateDto("first", "", "purchase", listOf(VariantDto("A", 100))))
        val second = service.createExperiment(ExperimentCreateDto("second", "", "purchase", listOf(VariantDto("A", 100))))
        val recorded = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val pending = pool.submit<Long> { TransactionTemplate(transactions).execute {
                service.startExperiment(first.id!!)
                val revision = changes.latestRevision()
                recorded.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                revision
            }!! }
            assertTrue(recorded.await(3, TimeUnit.SECONDS))
            val later = pool.submit {
                secondStarted.countDown()
                service.startExperiment(second.id!!)
            }
            assertTrue(secondStarted.await(1, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { later.get(200, TimeUnit.MILLISECONDS) }
            release.countDown()
            val firstRevision = pending.get(3, TimeUnit.SECONDS)
            later.get(3, TimeUnit.SECONDS)
            assertTrue(changes.latestRevision() > firstRevision)
            assertEquals(ExperimentStatus.ACTIVE, experiments.findById(first.id!!).orElseThrow().status)
            assertEquals(ExperimentStatus.ACTIVE, experiments.findById(second.id!!).orElseThrow().status)
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test
    fun `goal form binds saves updates and renders metric and event pages`() {
        assertTrue(get("/admin/experiments/new").contains("name=\"goalEventName\""))
        val fields = mapOf("key" to "checkout", "description" to "test", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100")
        val created = post("/admin/experiments", fields)
        assertEquals(302, created.statusCode(), created.body())
        val experiment = experiments.findByKey("checkout")!!
        assertEquals("purchase", experiment.goalEventName)
        assertEquals(302, post("/admin/experiments/${experiment.id}", fields + ("goalEventName" to "signup")).statusCode())
        assertEquals("signup", experiments.findByKey("checkout")!!.goalEventName)
        assertEquals(302, post("/admin/experiments/${experiment.id}", fields).statusCode())
        val shown = impressions.save(ImpressionLogEntity(experimentKey = "checkout", variant = "A", userId = "u"))
        conversions.save(ConversionLogEntity(experimentKey = "checkout", variant = "A", userId = "u", eventName = "purchase", impressionId = shown.id!!))
        val detail = get("/admin/experiments/${experiment.id}")
        assertTrue(detail.contains("100.00%"))
        assertTrue(detail.contains("95% 신뢰구간"))
        assertFalse(detail.contains("Winner"))
        assertTrue(get("/admin/experiments/${experiment.id}/events").contains("purchase"))
        assertTrue(get("/admin/simulator").contains("checkout"))
        assertTrue(get("/admin/experiments/${experiment.id}/edit").contains("purchase"))
        val updated = post("/admin/experiments/${experiment.id}", fields + ("goalEventName" to "signup"))
        assertEquals(400, updated.statusCode(), updated.body())
        assertEquals("purchase", experiments.findByKey("checkout")!!.goalEventName)
    }

    @Test
    fun `variants without samples render an unmeasured rate for their goal`() {
        val experiment = ExperimentEntity(key = "unsampled", description = "", goalEventName = "purchase")
        experiment.addVariant(VariantEntity(name = "A", weight = 100))
        val saved = experiments.save(experiment)
        val detail = "/admin/experiments/${saved.id}"
        val draft = get(detail)
        assertTrue(draft.contains("실험 준비") && draft.contains("purchase"))
        assertFalse(draft.contains("변형별 전환 성과") || draft.contains("배정 검정에 필요한 표본 부족"))
        assertFalse(draft.contains("id=\"experiment-explanation\""))
        service.startExperiment(saved.id!!)
        val html = get(detail)
        assertTrue(html.contains("첫 노출 대기") && html.contains("purchase"))
        assertTrue(html.contains("—"))
        assertFalse(html.contains("NaN"))
        assertTrue(get("/admin/experiments/${saved.id}/events").contains("purchase"))
    }

    @Test
    fun `duplicate key containing HTML is escaped in a form error and preserves the submitted key`() {
        val key = "<script>alert('한글')</script>"
        val fields = mapOf("key" to key, "description" to "test", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100")
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val response = post("/admin/experiments", fields)
        assertEquals(400, response.statusCode())
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/html"))
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow())
        assertTrue(response.body().contains("already exists"))
        assertTrue(response.body().contains("&lt;script&gt;"))
        assertFalse(response.body().contains(key))
        assertTrue(response.body().contains("name=\"key\""))
        assertEquals(1L, experiments.count())
    }

    @Test
    fun `invalid goal submissions receive a clear client error without creating an experiment`() {
        val response = post("/admin/experiments", mapOf("key" to "invalid", "description" to "test",
            "goalEventName" to " ", "variants[0].name" to "A", "variants[0].weight" to "100"))
        assertEquals(400, response.statusCode())
        assertTrue(response.body().contains("목표 이벤트"))
        assertEquals(0L, experiments.count())
    }

    @Test
    fun `activation freezes allocation and history is transactional rendered and retained`() {
        val fields = mapOf("key" to "locked", "description" to "before", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "50",
            "variants[1].name" to "B", "variants[1].weight" to "50")
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val id = experiments.findByKey("locked")!!.id!!
        val active = fields + ("status" to "ACTIVE")
        assertEquals(302, post("/admin/experiments/$id", active).statusCode())
        assertTrue(experiments.findById(id).orElseThrow().configurationLocked)
        assertFalse(get("/admin/experiments").contains("action=\"/admin/experiments/$id/delete\""))
        assertEquals(2, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)
        val edit = get("/admin/experiments/$id/edit")
        assertTrue(edit.contains("설정은 잠겨"))
        assertTrue(edit.contains("readonly"))
        listOf(
            active + mapOf("variants[0].weight" to "10", "variants[1].weight" to "90"),
            active + mapOf("variants[0].name" to "B", "variants[1].name" to "A"),
            active + ("key" to "renamed"), active + ("goalEventName" to "signup"),
            active + ("targetingRules[0].expression" to """prism:v1:{"attribute":"country","op":"eq","value":"KR"}"""),
            active + ("status" to "DRAFT")
        ).forEach { assertEquals(400, post("/admin/experiments/$id", it).statusCode()) }
        assertEquals(2, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)
        val endPath = "/admin/experiments/$id/end"
        val beforePause = endConfirmation(endPath)
        assertEquals(302, post("/admin/experiments/$id", active + ("status" to "PAUSED")).statusCode())
        assertEquals(400, post("/admin/experiments/$id", fields).statusCode())
        assertEquals(400, post("/admin/experiments/$id", active + mapOf("status" to "PAUSED", "variants[0].name" to "C")).statusCode())
        val ended = active + mapOf("status" to "ENDED", "description" to "<script>changed</script>")
        assertEquals(400, post("/admin/experiments/$id", ended).statusCode())
        assertTrue(get(endPath).contains("종료한 실험은 다시 시작할 수 없습니다."))
        val confirmation = endConfirmation(endPath)
        assertEquals(403, postRaw(http, endPath, confirmation).statusCode())
        assertEquals(400, post(endPath, confirmation - "confirmed").statusCode())
        assertEquals(400, post(endPath, confirmation - "editVersion").statusCode())
        assertEquals(409, post(endPath, beforePause).statusCode())
        assertEquals(ExperimentStatus.PAUSED, experiments.findById(id).orElseThrow().status)
        assertEquals(302, post(endPath, confirmation).statusCode())
        assertEquals(400, post("/admin/experiments/$id", active).statusCode())
        assertEquals(400, post("/admin/experiments/$id/delete", emptyMap()).statusCode())
        val history = changes.findTop50ByExperimentIdOrderByIdDesc(id)
        assertEquals(4, history.size)
        assertEquals("END", history.first().action)
        assertTrue(history.first().beforeSnapshot!!.contains("PAUSED"))
        assertTrue(history.first().afterSnapshot!!.contains("ENDED"))
        assertEquals(history.first().changedAt, changes.firstEndAt(id))
        assertEquals(302, post(endPath, confirmation).statusCode())
        assertEquals(4, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)
        assertEquals(302, post("/admin/experiments/$id", ended).statusCode())
        val html = get("/admin/experiments/$id")
        assertTrue(html.contains("설정 변경 이력"))
        assertTrue(html.contains("&lt;script&gt;changed&lt;/script&gt;"))
        assertFalse(html.contains("<script>changed</script>"))
        assertEquals(5, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)

        val draft = service.createExperiment(ExperimentCreateDto("draft", "", "purchase", listOf(VariantDto("A", 100))))
        service.deleteExperiment(draft.id!!)
        assertEquals(listOf("DELETE", "CREATE"), changes.findTop50ByExperimentIdOrderByIdDesc(draft.id!!).map { it.action })
    }

    @Test
    fun `saving an older active form after pause reports a conflict and preserves the pause`() {
        val experiment = service.createExperiment(ExperimentCreateDto("stale-form", "original", "purchase", listOf(VariantDto("A", 100))))
        val id = experiment.id!!
        service.startExperiment(id)
        val path = "/admin/experiments/$id"
        val firstTab = get("$path/edit")
        val fields = mapOf("key" to experiment.key, "goalEventName" to "purchase", "variants[0].name" to "A",
            "variants[0].weight" to "100", "description" to "original", "status" to "PAUSED")
        assertEquals(302, post(path, fields).statusCode())
        val stale = fields + mapOf("description" to "edited", "status" to "ACTIVE", "_csrf" to csrf(firstTab),
            "editVersion" to editVersion(firstTab))
        val response = postRaw(http, path, stale)
        assertEquals(409, response.statusCode(), response.body())
        assertEquals(editVersion(firstTab), editVersion(response.body()))
        assertTrue(response.body().contains("최신 설정"))
        val paused = experiments.findById(id).orElseThrow()
        assertEquals(ExperimentStatus.PAUSED, paused.status)
        assertEquals("original", paused.description)
        assertEquals(400, postRaw(http, path, stale - "editVersion").statusCode())
        assertEquals(302, post(path, fields + ("description" to "edited")).statusCode())
        assertEquals("edited", experiments.findById(id).orElseThrow().description)
    }

    @Test
    fun `concurrent start prevents a stale draft edit and audit rolls back with mutation`() {
        val draft = service.createExperiment(ExperimentCreateDto("race", "before", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50))))
        val id = draft.id!!
        val tx = TransactionTemplate(transactions)
        assertThrows(IllegalStateException::class.java) {
            tx.executeWithoutResult { service.startExperiment(id); throw IllegalStateException("rollback") }
        }
        assertEquals(ExperimentStatus.DRAFT, experiments.findById(id).orElseThrow().status)
        assertEquals(1, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)
        val workers = Executors.newSingleThreadExecutor()
        try {
            lateinit var stale: Future<*>
            tx.executeWithoutResult {
                service.startExperiment(id)
                val entered = CountDownLatch(1)
                stale = workers.submit {
                    entered.countDown()
                    service.updateExperiment(id, draft.editVersion, ExperimentUpdateDto("race", "after", "purchase", ExperimentStatus.DRAFT,
                        listOf(VariantDto("A", 10), VariantDto("B", 90))))
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertThrows(TimeoutException::class.java) { stale.get(100, TimeUnit.MILLISECONDS) }
            }
            assertInstanceOf(org.springframework.dao.OptimisticLockingFailureException::class.java,
                assertThrows(ExecutionException::class.java) { stale.get(5, TimeUnit.SECONDS) }.cause)
            assertEquals(ExperimentStatus.ACTIVE, experiments.findById(id).orElseThrow().status)
            assertEquals(2, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)
        } finally { workers.shutdownNow() }
    }

    @Test
    fun `layer ranges and holdout are validated locked audited and rendered`() {
        assertEquals(302, post("/admin/population/layers", mapOf("key" to "checkout", "description" to "Checkout tests")).statusCode())
        assertEquals(302, post("/admin/population/holdout", mapOf("key" to "global", "basisPoints" to "500")).statusCode())
        val lockedHoldout = post("/admin/population/holdout", mapOf("key" to "global", "basisPoints" to "600"))
        assertEquals(400, lockedHoldout.statusCode())
        assertTrue(lockedHoldout.body().contains("영구 홀드아웃은 설정 후 변경할 수 없습니다."), lockedHoldout.body())
        assertTrue(get("/admin/population").contains("고정됨"))
        assertTrue(get("/admin/population").contains("CREATE_LAYER"))
        val fields = mapOf("key" to "layer-a", "goalEventName" to "purchase", "variants[0].name" to "A",
            "variants[0].weight" to "100", "layerKey" to "checkout", "layerStart" to "0", "layerEnd" to "5000", "stickyBucketing" to "true")
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val id = experiments.findByKey("layer-a")!!.id!!
        assertEquals(400, post("/admin/experiments", fields + ("key" to "overlap")).statusCode())
        assertEquals(302, post("/admin/experiments", fields + mapOf("key" to "layer-b", "layerStart" to "5000", "layerEnd" to "10000")).statusCode())
        assertEquals(302, post("/admin/experiments/$id", fields + ("status" to "ACTIVE")).statusCode())
        val edit = get("/admin/experiments/$id/edit")
        assertTrue(edit.contains("value=\"checkout\""))
        assertTrue(edit.contains("name=\"stickyBucketing\" value=\"true\""))
        assertEquals(400, post("/admin/experiments/$id", fields + mapOf("status" to "ACTIVE", "layerEnd" to "6000")).statusCode())
        val endPath = "/admin/experiments/$id/end"
        assertEquals(302, post(endPath, endConfirmation(endPath)).statusCode())
        assertEquals(400, post("/admin/experiments", fields + ("key" to "reuse-ended")).statusCode())
        assertEquals(2, changes.findTop50ByExperimentIdOrderByIdDesc(0).size)
        assertTrue(changes.findTop50ByExperimentIdOrderByIdDesc(0).all { it.actor == "admin" })
    }

    @Test
    fun `database constraint failures render a sanitized conflict page`() {
        dataSource.connection.use { connection -> connection.createStatement().use {
            it.execute("ALTER TABLE experiments ADD CONSTRAINT review_conflict CHECK (description <> 'db-conflict')")
        } }
        try {
            val response = post("/admin/experiments", mapOf("key" to "conflict", "description" to "db-conflict",
                "goalEventName" to "purchase", "variants[0].name" to "A", "variants[0].weight" to "100"))
            assertEquals(409, response.statusCode(), response.body())
            assertTrue(response.body().contains("다른 변경과 충돌"))
            assertFalse(response.body().contains("review_conflict", ignoreCase = true))
            assertFalse(response.body().contains("insert into", ignoreCase = true))
            assertEquals(0L, experiments.count())
            assertEquals(0L, changes.count())
        } finally {
            dataSource.connection.use { connection -> connection.createStatement().use {
                it.execute("ALTER TABLE experiments DROP CONSTRAINT review_conflict")
            } }
        }
    }

    @Test
    fun `form errors preserve input allow correction and never partially update persisted state`() {
        val fields = mapOf("key" to "retained", "description" to "<script>keep me</script>", "goalEventName" to "purchase",
            "variants[0].name" to "control", "variants[0].weight" to "20",
            "variants[1].name" to "treatment", "variants[1].weight" to "30", "trafficAllocation" to "5",
            "startsAt" to "2030-01-01T00:00", "endsAt" to "2030-02-01T00:00", "guardrailEvents" to "failure\ncrash")
        val rejected = post("/admin/experiments", fields)
        assertEquals(400, rejected.statusCode(), rejected.body())
        assertTrue(rejected.body().contains("합계는 100"))
        assertTrue(rejected.body().contains("&lt;script&gt;keep me&lt;/script&gt;"))
        for (value in listOf("retained", "control", "treatment", "20", "30", "5", "2030-01-01T00:00", "2030-02-01T00:00")) {
            assertTrue(rejected.body().contains("value=\"$value\""), value)
        }
        assertTrue(rejected.body().contains("failure\ncrash"))
        assertEquals(0L, experiments.count())
        val valid = fields + mapOf("variants[0].weight" to "50", "variants[1].weight" to "50")
        assertEquals(302, postRaw(http, "/admin/experiments", valid + ("_csrf" to csrf(rejected.body()))).statusCode())
        val id = experiments.findByKey("retained")!!.id!!
        val invalidNumber = post("/admin/experiments/$id", valid + ("trafficAllocation" to "abc"))
        assertEquals(400, invalidNumber.statusCode(), invalidNumber.body())
        assertTrue(invalidNumber.body().contains("value=\"abc\""))
        assertTrue(invalidNumber.body().contains("action=\"/admin/experiments/$id\""))
        assertEquals(5, experiments.findById(id).orElseThrow().trafficAllocation)
        val invalidStatus = post("/admin/experiments/$id", valid + ("status" to "UNKNOWN"))
        assertEquals(400, invalidStatus.statusCode(), invalidStatus.body())
        assertTrue(invalidStatus.body().contains("value=\"UNKNOWN\""))
        assertEquals(1, changes.findTop50ByExperimentIdOrderByIdDesc(id).size)
    }

    @Test
    fun `experiment editing preserves precise schedule values and rejected date input`() {
        val startsAt = "2030-01-01T00:00:00.123456"
        val endsAt = "2030-01-02T00:00:00.654321"
        val fields = mapOf("key" to "precise-schedule", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100", "startsAt" to startsAt, "endsAt" to endsAt)
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val id = experiments.findByKey("precise-schedule")!!.id!!
        fun dateInput(html: String, name: String) = Regex("<input[^>]+name=\"$name\"[^>]*>").find(html)!!.value
        for (status in listOf("DRAFT", "SCHEDULED")) {
            assertEquals(302, post("/admin/experiments/$id", fields + mapOf("status" to status, "description" to "changed")).statusCode())
            val page = get("/admin/experiments/$id/edit")
            for ((name, value) in listOf("startsAt" to startsAt, "endsAt" to endsAt)) {
                val input = dateInput(page, name)
                assertTrue(input.contains("type=\"text\""), input)
                assertTrue(input.contains("value=\"$value\""), input)
                if (status == "SCHEDULED") assertTrue(input.contains("readonly"), input)
            }
            val saved = service.getExperimentById(id)
            assertTrue(java.time.LocalDateTime.parse(startsAt).isEqual(saved.startsAt))
            assertTrue(java.time.LocalDateTime.parse(endsAt).isEqual(saved.endsAt))
        }
        val rejected = post("/admin/experiments/$id", fields + ("startsAt" to "not-a-date"))
        assertEquals(400, rejected.statusCode())
        val input = dateInput(rejected.body(), "startsAt")
        assertTrue(input.contains("type=\"text\"") && input.contains("value=\"not-a-date\""), input)
        for (raw in listOf("2030-01-01T00:00:00.123000", "2030-01-01T00:00:00.000000", "0000-01-01T00:00")) {
            val invalidForm = post("/admin/experiments", fields + mapOf("startsAt" to raw, "variants[0].weight" to "99"))
            assertEquals(400, invalidForm.statusCode())
            val date = dateInput(invalidForm.body(), "startsAt")
            assertTrue(date.contains("type=\"text\"") && date.contains("value=\"$raw\""), date)
        }
    }

    @Test
    fun `invalid collection indices and field types return client errors without persistence`() {
        val fields = mapOf("key" to "binding", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100")
        listOf(
            fields + ("variants[256].name" to "B"),
            fields + ("targetingRules[-1].expression" to "true"),
            fields + ("variants[2].name" to "B"),
            fields + ("variants[99999999999999999999].name" to "B"),
            fields + ("trafficAllocation" to "abc"),
            fields + ("status" to "UNKNOWN")
        ).forEach { input ->
            val response = post("/admin/experiments", input)
            assertEquals(400, response.statusCode(), response.body())
        }
        assertEquals(0L, experiments.count())
        assertEquals(0L, changes.count())
        assertEquals(404, postRaw(http, "/admin/experiments/999999999", fields + mapOf("variants[256].name" to "B",
            "editVersion" to "0", "_csrf" to csrf(get("/admin/experiments/new")))).statusCode())
    }

    @Test
    fun `creation offers only draft status and rejects silently ignored transitions`() {
        val page = get("/admin/experiments/new")
        assertFalse(page.contains("value=\"SCHEDULED\""))
        val fields = mapOf("key" to "create-status", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100", "startsAt" to "2030-01-01T00:00")
        for (status in listOf("SCHEDULED", "ACTIVE", "PAUSED", "ENDED")) {
            assertEquals(400, post("/admin/experiments", fields + ("status" to status)).statusCode())
        }
        assertEquals(0L, experiments.count())
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val id = experiments.findByKey("create-status")!!.id!!
        assertTrue(get("/admin/experiments/$id/edit").contains("value=\"SCHEDULED\""))
    }

    @Test
    fun `targeting catalog preserves registered types and preview evaluates unsaved precise rules without writes`() {
        assertEquals(302, post("/admin/targeting/attributes", mapOf("name" to "age", "type" to "NUMBER", "description" to "나이")).statusCode())
        assertTrue(get("/admin/targeting").contains("나이"))
        assertEquals(400, post("/admin/targeting/attributes", mapOf("name" to "age", "type" to "STRING")).statusCode())
        assertEquals(TargetingAttributeType.NUMBER, targetingAttributes.findById("age").orElseThrow().type)
        assertTrue(get("/admin/experiments/new").contains("저장 전 타기팅 미리보기"))
        fun preview(rule: String, attrs: String): HttpResponse<String> {
            val json = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsString(mapOf("expressions" to listOf(rule), "attributes" to attrs))
            return http.send(HttpRequest.newBuilder(uri("/admin/targeting/preview")).header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", csrf(get("/admin/experiments/new"))).POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString())
        }
        val rule = """prism:v1:{"all":[{"attribute":"id","op":"eq","value":9007199254740993},{"not":{"attribute":"country","op":"eq","value":"US"}}]}"""
        val matched = preview(rule, """{"id":9007199254740993,"country":"KR"}""")
        assertEquals(200, matched.statusCode(), matched.body())
        assertTrue(matched.body().contains("\"matched\":true"))
        assertTrue(preview(rule, """{"id":9007199254740992,"country":"KR"}""").body().contains("\"matched\":false"))
        assertTrue(preview(rule, """{"id":"9007199254740993"}""").body().contains("\"matched\":false"))
        assertTrue(preview("""prism:v1:{"attribute":"age","op":"eq","value":29}""", """{"age":29}""").body().contains("\"matched\":true"))
        assertEquals(400, preview("prism:v2:{}", "{}").statusCode())
        assertEquals(400, preview(rule, """{"id":1,"id":2}""").statusCode())
        assertEquals(0L, experiments.count())
        assertEquals(0L, impressions.count())
        assertEquals(0L, conversions.count())
    }

    @Test
    fun `simulator distinguishes actual status from design preview and applies targeting attributes`() {
        val experiment = service.createExperiment(ExperimentCreateDto("targeting-preview", "", "purchase", listOf(VariantDto("A", 100)),
            targetingRules = listOf(TargetingRuleDto("""prism:v1:{"all":[{"attribute":"age","op":"gte","value":20},{"attribute":"country","op":"eq","value":"KR"}]}"""))))
        val fields = mapOf("experimentId" to experiment.id.toString(), "userId" to "u", "attributes" to """{"age":25,"country":"KR"}""")
        val actual = post("/admin/simulator/test", fields)
        assertEquals(200, actual.statusCode(), actual.body())
        assertTrue(actual.body().contains("실험 상태가 ACTIVE가 아닙니다"))
        assertFalse(actual.body().contains("배정 완료!"))
        val design = post("/admin/simulator/test", fields + ("previewMode" to "DRAFT"))
        assertTrue(design.body().contains("배정 완료!"), design.body())
        val mismatch = post("/admin/simulator/test", fields + mapOf("previewMode" to "DRAFT", "attributes" to """{"age":"25","country":"KR"}"""))
        assertTrue(mismatch.body().contains("타기팅 조건에 일치하지 않습니다"))
        val invalid = post("/admin/simulator/test", fields + ("attributes" to "[]"))
        assertTrue(invalid.body().contains("샘플 속성은 최대 100개 필드의 JSON 객체"))
        assertFalse(invalid.body().contains("배정 완료!"))
        assertEquals(0L, impressions.count())
        assertEquals(0L, conversions.count())
    }

    @Test
    fun `the logo is public while experiment charts require a session`() {
        HttpClient.newHttpClient().use { guest ->
            fun fetch(path: String) = guest.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertTrue(fetch("/login").body().contains("href=\"/prism.svg\""))
            val logo = fetch("/prism.svg")
            assertEquals(200, logo.statusCode())
            assertTrue(logo.headers().firstValue("Content-Type").orElse("").startsWith("image/svg+xml"))
            assertEquals(302, fetch("/admin/experiments/1/conversion-trends").statusCode())
        }
    }

    @Test
    fun `admin pages render one heading and mark the matching navigation link`() {
        for (section in listOf("events", "simulator", "targeting", "pipeline", "population", "environments")) {
            val page = get("/admin/$section")
            assertEquals(1, Regex("""<header class="prism-page-head">""").findAll(page).count(), section)
            assertEquals(1, Regex("aria-current=\"location\"").findAll(page).count(), section)
            assertTrue(Regex("""<a [^>]*href="/admin/$section"[^>]*aria-current="location"[^>]*>""").containsMatchIn(page), section)
        }
    }

    @Test
    fun `unmapped admin paths render a styled 404 with a way back`() {
        val request = HttpRequest.newBuilder(uri("/admin/missing-page")).header("Accept", "text/html").GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(404, response.statusCode())
        val html = response.body()
        assertTrue(html.contains("/css/admin.css"))
        assertTrue(html.contains("오류 404"))
        assertTrue(html.contains("""href="/admin/experiments">실험 목록으로 돌아가기"""))
    }

    @Test
    fun `server failures render the styled fallback without exposing exception details`(@Autowired context: WebApplicationContext) {
        val request = MockMvcRequestBuilders.get("/error").accept("text/html")
            .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, 500)
            .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_MESSAGE, "internal details")
        val response = MockMvcBuilders.webAppContextSetup(context).build().perform(request).andReturn().response
        assertEquals(500, response.status)
        val html = response.getContentAsString(StandardCharsets.UTF_8)
        assertTrue(html.contains("/css/admin.css") && html.contains("오류 500"))
        assertTrue(html.contains("잠시 후 다시 시도하세요."))
        assertFalse(html.contains("internal details"))
    }

    @Test
    fun `pipeline page shows unconfigured as unknown and never fabricates healthy counts`() {
        val page = get("/admin/pipeline")
        assertTrue(page.contains("<h2>수집 상태</h2>"))
        assertTrue(page.contains("미설정"))
        assertTrue(page.contains("미확인"))
        assertFalse(page.contains("API 모드:"))
    }

    @Test
    fun `simulator displays nonparticipation for excluded users and closed periods without logging exposure`() {
        val zero = service.createExperiment(ExperimentCreateDto("zero", "", "purchase",
            listOf(VariantDto("A", 100)), trafficAllocation = 0))
        val expired = service.createExperiment(ExperimentCreateDto("expired", "", "purchase",
            listOf(VariantDto("A", 100)), endsAt = java.time.LocalDateTime.of(2020, 1, 1, 0, 0)))
        val included = service.createExperiment(ExperimentCreateDto("included", "", "purchase", listOf(VariantDto("A", 100))))
        assertFalse(get("/admin/simulator").contains("<strong>미참여</strong>"))
        for (experiment in listOf(zero, expired)) {
            val response = post("/admin/simulator/test", mapOf("experimentId" to experiment.id.toString(), "userId" to "u", "previewMode" to "DRAFT"))
            assertEquals(200, response.statusCode(), response.body())
            assertTrue(response.body().contains("<strong>미참여</strong>"))
            assertFalse(response.body().contains("배정 완료!"))
        }
        val assigned = post("/admin/simulator/test", mapOf("experimentId" to included.id.toString(), "userId" to "u", "previewMode" to "DRAFT"))
        assertEquals(200, assigned.statusCode(), assigned.body())
        assertTrue(assigned.body().contains("배정 완료!"))
        assertFalse(assigned.body().contains("<strong>미참여</strong>"))
        assertEquals(0L, impressions.count())
        assertEquals(0L, conversions.count())
    }

    @Test
    fun `concurrent scheduler ticks start once skip missed windows and respect paused reservations`() {
        val now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).withNano(0)
        fun scheduled(key: String, start: java.time.LocalDateTime, end: java.time.LocalDateTime) =
            experiments.save(ExperimentEntity(key = key, description = "", goalEventName = "purchase",
                status = ExperimentStatus.SCHEDULED, configurationLocked = true, startsAt = start, endsAt = end).apply {
                addVariant(VariantEntity(name = "A", weight = 100))
            })
        val due = scheduled("due", now.minusMinutes(1), now.plusHours(1))
        val missed = scheduled("missed", now.minusHours(2), now.minusHours(1))
        val paused = scheduled("paused-reservation", now.minusMinutes(1), now.plusHours(1))
        service.pauseExperiment(paused.id!!)
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val tasks = (1..2).map {
                workers.submit {
                    start.await()
                    io.github.silbaram.prism.admin.service.ExperimentScheduler(experiments, service, true).tick()
                }
            }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally { workers.shutdownNow() }
        assertEquals(ExperimentStatus.ACTIVE, experiments.findById(due.id!!).orElseThrow().status)
        assertEquals(ExperimentStatus.ENDED, experiments.findById(missed.id!!).orElseThrow().status)
        assertEquals(ExperimentStatus.PAUSED, experiments.findById(paused.id!!).orElseThrow().status)
        for (experiment in listOf(due, missed)) {
            val history = changes.findTop50ByExperimentIdOrderByIdDesc(experiment.id!!)
            assertEquals(1, history.size)
            assertEquals("SCHEDULE", history.single().action)
            assertEquals("system:scheduler", history.single().actor)
        }
    }

    @Test
    fun `scheduled experiments activate and end once and include named guardrails in the audit`() {
        val start = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1).withNano(0)
        val end = start.plusHours(1)
        val fields = mapOf("key" to "scheduled", "description" to "", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100", "trafficAllocation" to "5",
            "startsAt" to start.toString(), "endsAt" to end.toString(), "guardrailEvents" to "payment_failed\ncrash")
        assertEquals(302, post("/admin/experiments", fields).statusCode())
        val id = experiments.findByKey("scheduled")!!.id!!
        assertEquals(400, post("/admin/experiments/$id", fields + ("status" to "ACTIVE")).statusCode())
        val path = "/admin/experiments/$id"
        val page = get("$path/preflight")
        assertTrue(page.contains("실험 예약"))
        assertEquals(302, post("$path/start", mapOf("editVersion" to experiments.findById(id).orElseThrow().editVersion.toString(),
            "reviewed" to "true", "schedule" to "true", "launchVersion" to launchVersion(page))).statusCode())
        assertFalse(experiments.findScheduleCandidates(start.minusSeconds(1)).contains(id))
        assertTrue(experiments.findScheduleCandidates(start).contains(id))
        service.advanceSchedule(id, start.minusSeconds(1))
        assertEquals(ExperimentStatus.SCHEDULED, experiments.findById(id).orElseThrow().status)
        service.advanceSchedule(id, start)
        service.advanceSchedule(id, start)
        assertEquals(ExperimentStatus.ACTIVE, experiments.findById(id).orElseThrow().status)
        service.pauseExperiment(id)
        service.advanceSchedule(id, end)
        service.advanceSchedule(id, end)
        assertEquals(ExperimentStatus.ENDED, experiments.findById(id).orElseThrow().status)
        val history = changes.findTop50ByExperimentIdOrderByIdDesc(id)
        assertEquals("admin", history.single { it.action == "SET_SCHEDULE" }.actor)
        assertEquals(2, history.count { it.action == "SCHEDULE" })
        assertTrue(history.filter { it.action == "SCHEDULE" }.all { it.actor == "system:scheduler" })
        assertEquals("admin", history.last().actor)
        assertTrue(get("/admin/experiments/$id/edit").contains("payment_failed\ncrash") ||
            get("/admin/experiments/$id/edit").contains("crash\npayment_failed"))
    }

    @Test
    fun `participation may expand while metric definitions remain fixed and invalid input is rejected`() {
        val fields = mapOf("key" to "operations", "description" to "", "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "100", "trafficAllocation" to "5",
            "guardrailEvents" to "payment_failed")
        assertEquals(400, post("/admin/experiments", fields + ("trafficAllocation" to "101")).statusCode())
        assertEquals(400, post("/admin/experiments", fields + ("guardrailEvents" to "purchase")).statusCode())
        assertEquals(400, post("/admin/experiments", fields + ("targetingRules[0].expression" to "age >")).statusCode())
        assertEquals(400, post("/admin/experiments", fields + ("startsAt" to "not-a-date")).statusCode())
        assertEquals(400, post("/admin/experiments", fields + ("description" to "x".repeat(256))).statusCode())
        val withBlankRow = fields + ("targetingRules[0].expression" to "  ")
        assertEquals(302, post("/admin/experiments", withBlankRow).statusCode())
        val id = experiments.findByKey("operations")!!.id!!
        val active = withBlankRow + ("status" to "ACTIVE")
        assertEquals(302, post("/admin/experiments/$id", active).statusCode())
        assertEquals(302, post("/admin/experiments/$id", active + ("trafficAllocation" to "25")).statusCode())
        assertEquals(400, post("/admin/experiments/$id", active).statusCode())
        assertEquals(400, post("/admin/experiments/$id", active + mapOf("trafficAllocation" to "25", "guardrailEvents" to "other")).statusCode())
        val shown = impressions.save(ImpressionLogEntity(experimentKey = "operations", variant = "A", userId = "u"))
        conversions.save(ConversionLogEntity(experimentKey = "operations", variant = "A", userId = "u", eventName = "payment_failed", impressionId = shown.id!!))
        assertTrue(get("/admin/experiments/$id/events").contains("가드레일"))
        val missing = http.send(HttpRequest.newBuilder(uri("/admin/experiments/999999999")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(404, missing.statusCode())
    }

    private fun automationForm(id: Long, steps: String = "25, 50") = mapOf(
        "editVersion" to service.getExperimentById(id).editVersion.toString(),
        "minutes" to "5", "steps" to steps, "confirmed" to "true",
        "fingerprint" to Regex("""name="fingerprint"[^>]*value="([a-f0-9]+)"""").find(
            get("/admin/experiments/$id/guardrails"))!!.groupValues[1])

    private fun automatedExperiment(key: String): Long {
        val id = service.createExperiment(ExperimentCreateDto(key, "", "paid",
            listOf(VariantDto("A", 50), VariantDto("B", 50)), trafficAllocation = 10,
            guardrailEventNames = setOf("failed"))).id!!
        guardrails.configure(id, GuardrailRuleInput("failed", "A", 2, 50.toBigDecimal(), "oncall", true, -1))
        service.startExperiment(id)
        return id
    }

    private fun concurrentChecks(id: Long) {
        Executors.newFixedThreadPool(2).use { pool ->
            (1..2).map { pool.submit { guardrails.check(id) } }.forEach { it.get(10, TimeUnit.SECONDS) }
        }
    }

    @Test
    fun `guardrail automation requires explicit valid terms and can return to manual without changing traffic`() {
        val id = automatedExperiment("manual")
        val path = "/admin/experiments/$id/guardrails/automation"
        val fields = automationForm(id)
        for (step in listOf("10", "25,25", "40,20", "101", "20,,40", "0", "2 0", "1.5")) {
            assertEquals(400, post(path, fields + ("steps" to step)).statusCode(), step)
        }
        for (bad in listOf("minutes" to "0", "minutes" to "10081", "confirmed" to "false"))
            assertEquals(400, post(path, fields + bad).statusCode())
        assertNull(service.getExperimentById(id).automation)
        assertEquals(302, post(path, fields + ("steps" to "")).statusCode())
        assertEquals(409, post(path, fields).statusCode())
        assertTrue(get("/admin/experiments/$id/guardrails").contains("추가 확대 없이"))
        assertThrows(io.github.silbaram.prism.admin.exception.AdminValidationException::class.java) {
            guardrails.configure(id, GuardrailRuleInput("failed", "A", 2, 50.toBigDecimal(), "oncall", false, 0))
        }
        assertEquals(302, post("$path/disable", mapOf("editVersion" to service.getExperimentById(id).editVersion.toString())).statusCode())
        val exp = service.getExperimentById(id)
        assertEquals(10, exp.trafficAllocation)
        assertNull(exp.automation)
        assertEquals("AUTOMATION_OFF", service.getChangeHistory(id).first().action)
    }

    @Test
    fun `guardrail automation requires every event monitored for expansion and expires when manually paused`() {
        val id = service.createExperiment(ExperimentCreateDto("partial-watch", "", "paid",
            listOf(VariantDto("A", 50), VariantDto("B", 50)), trafficAllocation = 10,
            guardrailEventNames = setOf("failed", "crash"))).id!!
        val path = "/admin/experiments/$id/guardrails/automation"
        val rule = GuardrailRuleInput("failed", "A", 2, 50.toBigDecimal(), "oncall", true, -1)
        service.startExperiment(id)
        guardrails.configure(id, rule)
        val partial = automationForm(id)
        assertEquals(400, post(path, partial).statusCode())
        guardrails.configure(id, rule.copy(eventName = "crash", minimumUsers = 100))
        assertEquals(409, post(path, partial).statusCode())
        assertEquals(302, post(path, automationForm(id)).statusCode())
        assertTrue(get("/admin/experiments/$id/guardrails").contains("0 / 100명"))
        service.pauseExperiment(id)
        assertNull(service.getExperimentById(id).automation)
        service.startExperiment(id)
        assertNull(service.getExperimentById(id).automation)
    }

    @Test
    fun `guardrails exclude future exposures and failures in both cumulative and stage counts`() {
        val key = "clock-skew"
        val id = automatedExperiment(key)
        assertEquals(302, post("/admin/experiments/$id/guardrails/automation", automationForm(id)).statusCode())
        val now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val future = now.plusHours(1)
        for (arm in listOf("A", "B")) {
            repeat(2) { n ->
                val shown = impressions.save(ImpressionLogEntity(experimentKey = key, variant = arm,
                    userId = "$arm-$n", timestamp = now))
                if (arm == "B") conversions.save(ConversionLogEntity(experimentKey = key, variant = arm,
                    userId = shown.userId, impressionId = shown.id!!, eventName = "failed", timestamp = future))
            }
        }
        val ahead = impressions.save(ImpressionLogEntity(experimentKey = key, variant = "B",
            userId = "ahead", timestamp = future))
        conversions.save(ConversionLogEntity(experimentKey = key, variant = "B",
            userId = ahead.userId, impressionId = ahead.id!!, eventName = "failed", timestamp = now))
        guardrails.check(id)
        assertTrue(guardrailAlerts.findAll().isEmpty())
        val names = listOf("failed")
        val current = conversions.guardrailUsers(key, names, now)
        assertEquals(2L, current.single { it.variant == "B" }.users)
        val page = get("/admin/experiments/$id/guardrails")
        assertTrue(page.contains("<th>B</th><td>2</td>"))
        assertTrue(page.contains("B 2 / 2명"))
        val later = conversions.guardrailUsers(key, names, future, future)
        assertEquals(3L, later.single { it.eventName == "failed" }.users)
        assertEquals(1L, later.single { it.eventName == "failed" }.stageUsers)
        assertEquals(1L, later.single { it.variant == "B" && it.eventName == null }.stageUsers)
    }

    @Test
    fun `guardrail automation expands one stage at a time and cannot reuse the previous stage sample`() {
        val key = "guarded-growth"
        val id = automatedExperiment(key)
        val path = "/admin/experiments/$id/guardrails"
        assertEquals(302, post("$path/automation", automationForm(id)).statusCode())
        assertTrue(get(path).contains("다음 참여 25%"))
        assertTrue(get("/admin/experiments/$id").contains("가드레일 자동화 사용 중"))
        val now = LocalDateTime.now(ZoneOffset.UTC)
        fun show(variant: String, user: Int, ago: Long) = impressions.save(ImpressionLogEntity(
            experimentKey = key, variant = variant, userId = "$variant-$user", timestamp = now.minusMinutes(ago)))
        fun ageStage(minutes: Long) = org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
            "update experiments set guardrail_stage_at=? where id=?", now.minusMinutes(minutes), id)
        ageStage(30)
        show("A", 1, 12)
        show("A", 1, 12)
        val old = show("B", 1, 12)
        show("B", 2, 12)
        // Simulate on-time arrivals from an earlier stage, not a delayed batch arriving now.
        fun onTime() = org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
            "update log_impression set received_at=timestamp where experiment_key=?", key)
        onTime()
        guardrails.check(id)
        assertEquals(10, service.getExperimentById(id).trafficAllocation)
        show("A", 2, 12)
        onTime()
        guardrails.check(id)
        assertEquals(10, service.getExperimentById(id).trafficAllocation, "SRM still lacks five expected users per arm")
        for (v in listOf("A", "B")) for (user in 3..5) show(v, user, 12)
        onTime()
        concurrentChecks(id)
        assertEquals(25, service.getExperimentById(id).trafficAllocation)
        assertEquals(1, service.getChangeHistory(id).count { it.action == "AUTO_INCREASE" })
        ageStage(10)
        guardrails.check(id)
        assertEquals(25, service.getExperimentById(id).trafficAllocation)
        for (v in listOf("A", "B")) for (user in 6..10) show(v, user, 2)
        conversions.save(ConversionLogEntity(experimentKey = key, variant = old.variant, userId = old.userId,
            impressionId = old.id!!, eventName = "failed"))
        ageStage(3)
        guardrails.check(id)
        assertEquals(25, service.getExperimentById(id).trafficAllocation)
        ageStage(10)
        concurrentChecks(id)
        assertEquals(50, service.getExperimentById(id).trafficAllocation)
        assertEquals(2, service.getChangeHistory(id).count { it.action == "AUTO_INCREASE" })
        assertTrue(get(path).contains("추가 확대 없이"))
        service.endExperiment(id, service.getExperimentById(id).editVersion)
        assertNull(service.getExperimentById(id).automation)
    }

    @Test
    fun `quality outage prevents expansion with adequate samples and requires fresh healthy interval`() {
        val key = "collection-incident"
        val id = automatedExperiment(key)
        assertEquals(302, post("/admin/experiments/$id/guardrails/automation", automationForm(id)).statusCode())
        val jdbc = org.springframework.jdbc.core.JdbcTemplate(dataSource)
        val now = LocalDateTime.now(ZoneOffset.UTC)
        jdbc.update("UPDATE experiments SET guardrail_stage_at=? WHERE id=?", now.minusMinutes(10), id)
        for (v in listOf("A", "B")) repeat(5) { n ->
            impressions.save(ImpressionLogEntity(experimentKey = key, variant = v, userId = "$v-$n"))
        }
        val stuck = PipelineInboxEntity("stuck", "pending", "{}", createdAt = now.minusMinutes(6))
        inbox.saveAndFlush(stuck)
        try {
            concurrentChecks(id)
            assertEquals(10, service.getExperimentById(id).trafficAllocation)
            val alert = qualityAlerts.findByExperimentIdAndClosedAtIsNull(id).single()
            assertTrue(alert.summary.contains("대기열"))
            assertEquals("oncall", alert.recipient)
            assertTrue(guardrailAlerts.findAll().isEmpty())
            assertTrue(get("/admin/experiments/$id/quality").contains("대기열"))
            assertTrue(get("/admin/experiments/$id").contains("데이터 품질 경보"))
            val requests = mutableListOf<Pair<String, String>>()
            val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/notify") { exchange ->
                exchange.use {
                    requests.add(it.requestHeaders.getFirst("Idempotency-Key") to it.requestBody.bufferedReader().readText())
                    it.sendResponseHeaders(if (requests.size == 1) 503 else 204, -1)
                }
            }
            server.start()
            try {
                val webhook = GuardrailWebhook("http://127.0.0.1:${server.address.port}/notify", "")
                val sender = io.github.silbaram.prism.admin.service.QualityNotifications(qualityAlerts, webhook, transactions, jdbc, true)
                repeat(2) { sender.deliverDue(now.plusSeconds(10)) }
                repeat(2) { sender.deliverDue(now.plusMinutes(2)) }
                assertEquals(2, requests.size)
                assertEquals(requests.first(), requests.last())
                assertEquals("prism-quality-default.development.default-${alert.id}", requests.first().first)
                assertTrue("quality.blocked" in requests.first().second)
            } finally { server.stop(0) }
        } finally { inbox.deleteById(stuck.id) }
        concurrentChecks(id)
        assertTrue(qualityAlerts.findByExperimentIdAndClosedAtIsNull(id).isEmpty())
        assertEquals(10, service.getExperimentById(id).trafficAllocation)
        jdbc.update("UPDATE quality_alerts SET closed_at=? WHERE experiment_id=?", now.minusMinutes(6), id)
        concurrentChecks(id)
        assertEquals(25, service.getExperimentById(id).trafficAllocation)
        assertEquals(1, service.getChangeHistory(id).count { it.action == "AUTO_INCREASE" })
    }

    @Test
    fun `quality holds a skewed rollout stage despite a balanced cumulative split`() {
        val key = "quality-skewed-stage"
        val id = automatedExperiment(key)
        assertEquals(302, post("/admin/experiments/$id/guardrails/automation", automationForm(id)).statusCode())
        val now = LocalDateTime.now(ZoneOffset.UTC)
        org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
            "UPDATE experiments SET guardrail_stage_at=? WHERE id=?", java.sql.Timestamp.from(
                now.minusMinutes(2).toInstant(ZoneOffset.UTC)), id)
        for (variant in listOf("A", "B")) repeat(40) {
            val earlier = variant == "B" && it >= 5
            impressions.save(ImpressionLogEntity(experimentKey = key, userId = "$variant-$it", variant = variant,
                timestamp = if (earlier) now.minusMinutes(3) else now))
        }
        val result = quality.inspect(service.getExperimentWithVariants(id), now.plusSeconds(1), guardrails.pipelineObservation())
        assertEquals(80L, result.users)
        assertEquals(45L, result.stageUsers)
        assertEquals("MISMATCH", result.stageSrm?.status?.name)
        assertTrue(result.issues.single().startsWith("현재 단계"))
        assertFalse(result.canExpand)
    }

    @Test
    fun `quality distinguishes silent arms delayed records repeated views SRM and attribution conflicts`() {
        val key = "quality-by-arm"
        val id = automatedExperiment(key)
        val now = LocalDateTime.now(ZoneOffset.UTC)
        val jdbc = org.springframework.jdbc.core.JdbcTemplate(dataSource)
        jdbc.update("UPDATE experiment_changes SET changed_at=? WHERE experiment_id=?", java.sql.Timestamp.from(
            now.minusMinutes(30).toInstant(ZoneOffset.UTC)), id)
        fun show(v: String, user: String, ago: Long = 0) = impressions.save(ImpressionLogEntity(
            experimentKey = key, userId = user, variant = v, timestamp = now.minusMinutes(ago)))
        repeat(40) { show("A", "u-$it") }
        repeat(3) { show("A", "u-0") }
        show("B", "other", 20)
        fun report() = quality.inspect(service.getExperimentWithVariants(id), now.plusSeconds(10), guardrails.pipelineObservation())
        val missing = report()
        assertEquals(40L, missing.rows.first().users)
        assertEquals("MISMATCH", missing.srm.status.name)
        assertTrue(missing.rows.last().silent)
        assertEquals(1L, missing.rows.last().lateExposures)
        assertFalse(missing.canExpand)
        val shared = show("B", "u-0")
        conversions.save(ConversionLogEntity(experimentKey = key, variant = "A", userId = "mismatch",
            impressionId = shared.id!!, eventName = "paid", timestamp = now.minusMinutes(7)))
        val mixed = report()
        assertTrue(mixed.rows.all { it.crossed == 1L })
        assertEquals(1L, mixed.rows.first().lateConversions)
        assertEquals(1L, mixed.rows.first().conflicts)
        assertFalse(mixed.rows.last().silent)
        assertEquals("INVALID_DATA", mixed.srm.status.name)
        guardrails.check(id)
        assertTrue(get("/admin/experiments/$id/quality").contains("복수 변형 노출"))
        service.pauseExperiment(id)
        assertTrue(qualityAlerts.findByExperimentIdAndClosedAtIsNull(id).isEmpty())
    }

    @Test
    fun `guardrail automation detects stage harm resets on recovery and pauses once with an audit trail`() {
        val key = "guarded-pause"
        val id = automatedExperiment(key)
        val path = "/admin/experiments/$id/guardrails"
        assertEquals(302, post("$path/automation", automationForm(id)).statusCode())
        val jdbc = org.springframework.jdbc.core.JdbcTemplate(dataSource)
        val now = LocalDateTime.now(ZoneOffset.UTC)
        jdbc.update("update experiments set guardrail_stage_at=? where id=?", now.minusMinutes(20), id)
        fun show(v: String, user: Int, ago: Long) = impressions.save(ImpressionLogEntity(experimentKey = key,
            variant = v, userId = "$v-$user", timestamp = now.minusMinutes(ago)))
        fun fail(imp: ImpressionLogEntity) = conversions.save(ConversionLogEntity(experimentKey = key,
            userId = imp.userId, variant = imp.variant, impressionId = imp.id!!, eventName = "failed"))
        for (v in listOf("A", "B")) repeat(5) { show(v, it, 30) }
        val a = show("A", 6, 10)
        show("A", 7, 10)
        fail(show("B", 6, 10))
        val b = show("B", 7, 10)
        guardrails.check(id)
        val first = guardrailAlerts.findAll().single()
        assertNotNull(first.stageSince)
        assertEquals(2L, first.variantExposed)
        assertEquals(10, service.getExperimentById(id).trafficAllocation)
        fail(a)
        guardrails.check(id)
        guardrails.check(id)
        assertEquals("악화 조건 해제", guardrailAlerts.findAll().single().closeReason)
        assertEquals(10, service.getExperimentById(id).trafficAllocation)
        fail(b)
        guardrails.check(id)
        assertEquals(ExperimentStatus.ACTIVE, service.getExperimentById(id).status)
        val alert = guardrailAlerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).single()
        jdbc.update("update guardrail_alerts set opened_at=? where id=?", now.minusMinutes(6), alert.id)
        concurrentChecks(id)
        val paused = service.getExperimentById(id)
        assertEquals(ExperimentStatus.PAUSED, paused.status)
        assertNull(paused.automation)
        assertEquals("가드레일 자동 일시중지", guardrailAlerts.findById(alert.id!!).orElseThrow().closeReason)
        val audit = service.getChangeHistory(id).single { it.action == "AUTO_PAUSE" }
        assertEquals("guardrail#${alert.id}", audit.actor)
        assertTrue(get(path).contains("가드레일 자동 일시중지"))
        service.updateExperiment(id, paused.editVersion, ExperimentUpdateDto(key, "원인 확인 중", "paid",
            ExperimentStatus.PAUSED, listOf(VariantDto("A", 50), VariantDto("B", 50)), trafficAllocation = 10,
            guardrailEventNames = setOf("failed")))
        assertTrue(get("/admin/experiments/$id").contains("실험을 자동으로 일시중지했습니다"))
        service.startExperiment(id)
        guardrails.check(id)
        assertNull(service.getExperimentById(id).automation)
        assertEquals("START", service.getChangeHistory(id).first().action)
        service.pauseExperiment(id)
        assertFalse(get("/admin/experiments/$id").contains("실험을 자동으로 일시중지했습니다"))
    }

    @Test
    fun `draft edits cannot silently invalidate an enabled guardrail`() {
        val variants = listOf(VariantDto("control", 50), VariantDto("new", 50))
        val exp = service.createExperiment(ExperimentCreateDto("guardrail-design", "", "paid", variants, guardrailEventNames = setOf("failed")))
        val rule = GuardrailRuleInput("failed", "control", 1, java.math.BigDecimal.ONE, "oncall", true, -1)
        guardrails.configure(exp.id!!, rule)
        val draft = ExperimentUpdateDto(exp.key, "", "paid", ExperimentStatus.DRAFT, variants, guardrailEventNames = setOf("failed"))
        for (change in listOf(draft.copy(guardrailEventNames = emptySet()), draft.copy(variants = listOf(VariantDto("new", 100))),
                draft.copy(status = ExperimentStatus.ACTIVE, variants = listOf(VariantDto("control", 100), VariantDto("new", 0))))) {
            val error = assertThrows(IllegalArgumentException::class.java) { service.updateExperiment(exp.id!!, exp.editVersion, change) }
            assertTrue(error.message.orEmpty().contains("failed"))
        }
        val version = guardrailRules.findByExperimentIdAndEventName(exp.id!!, "failed")!!.version
        guardrails.configure(exp.id!!, rule.copy(enabled = false, version = version))
        service.updateExperiment(exp.id!!, exp.editVersion, draft.copy(guardrailEventNames = emptySet()))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `pause and resume between scheduled checks starts a new alert episode`(scheduledEnd: Boolean) {
        val variants = listOf(VariantDto("A", 50), VariantDto("B", 50))
        val endsAt = if (scheduledEnd) LocalDateTime.now(ZoneOffset.UTC).plusDays(1).withNano(0) else null
        val exp = service.createExperiment(ExperimentCreateDto("guardrail-state", "", "paid", variants, endsAt = endsAt,
            guardrailEventNames = setOf("failed")))
        val id = exp.id!!
        guardrails.configure(id, GuardrailRuleInput("failed", "A", 1, java.math.BigDecimal.ONE, "oncall", true, -1))
        service.startExperiment(id)
        impressions.save(ImpressionLogEntity(experimentKey = exp.key, variant = "A", userId = "alice"))
        val b = impressions.save(ImpressionLogEntity(experimentKey = exp.key, variant = "B", userId = "bob"))
        conversions.save(ConversionLogEntity(experimentKey = exp.key, variant = "B", userId = "bob", eventName = "failed", impressionId = b.id!!))
        guardrails.check(id)
        val original = guardrailAlerts.findAll().single()
        val edit = ExperimentUpdateDto(exp.key, "", "paid", ExperimentStatus.PAUSED, variants, endsAt = endsAt, guardrailEventNames = setOf("failed"))
        service.updateExperiment(id, experiments.findById(id).orElseThrow().editVersion, edit)
        assertEquals("운영자 일시중지", guardrailAlerts.findById(original.id!!).orElseThrow().closeReason)
        val running = service.startExperiment(id)
        assertFalse(guardrails.pause(id, original.id!!, running.editVersion))
        assertEquals(1L, guardrailAlerts.count(), "A rejected pause must not create an alert")
        guardrails.check(id)
        val fresh = guardrailAlerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).single()
        assertNotEquals(original.id, fresh.id)
        if (endsAt != null) service.advanceSchedule(id, endsAt) else service.endExperiment(id, running.editVersion)
        assertEquals("감시 종료", guardrailAlerts.findById(fresh.id!!).orElseThrow().closeReason)
    }

    @Test
    fun `guardrail notification links open the specific historical alert and its event`() {
        val exp = service.createExperiment(ExperimentCreateDto("guardrail-links", "", "paid", listOf(VariantDto("A", 50), VariantDto("B", 50)),
            guardrailEventNames = setOf("a-first", "payment-failed")))
        val id = exp.id!!
        guardrails.configure(id, GuardrailRuleInput("payment-failed", "A", 1, java.math.BigDecimal.ONE, "oncall", true, -1))
        val rule = guardrailRules.findByExperimentIdAndEventName(id, "payment-failed")!!
        val now = LocalDateTime.now(ZoneOffset.UTC)
        val oldest = guardrailAlerts.saveAll((1..31).map { GuardrailAlertEntity(rule = rule, variant = "B", controlVariant = "A",
            controlUsers = 0, controlExposed = 1, variantUsers = 1, variantExposed = 1, minimumUsers = 1,
            thresholdPoints = java.math.BigDecimal.ONE, recipient = "oncall", openedAt = now, closedAt = now, closeReason = "감시 종료") }).first()
        val path = "/admin/experiments/$id/guardrails"
        val element = """id="alert-${oldest.id}""""
        assertFalse(get(path).contains(element))
        val linked = get("$path?alertId=${oldest.id}")
        assertTrue(linked.contains(element))
        assertTrue(linked.contains("""name="eventName" value="payment-failed""""))
        val other = qaExperiment("unrelated-guardrail")
        val foreign = http.send(HttpRequest.newBuilder(uri("/admin/experiments/${other.id}/guardrails?alertId=${oldest.id}")).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        assertEquals(404, foreign.statusCode())
    }

    @Test
    fun `guardrails compare unique attributed users against an explicit control and pause only a current breach`() {
        val key = "guardrail-checkout"
        val event = "payment_failed"
        val experiment = service.createExperiment(ExperimentCreateDto(key, "", "paid",
            listOf(VariantDto("B", 45), VariantDto("C", 10), VariantDto("A", 45)), guardrailEventNames = setOf(event, "cancel")))
        val id = experiment.id!!
        val path = "/admin/experiments/$id/guardrails"
        val fields = mapOf("eventName" to event, "controlVariant" to "A", "minimumUsers" to "4",
            "thresholdPoints" to "25.00", "recipient" to "payment-team", "enabled" to "true", "version" to "-1")
        assertTrue(get("/admin/experiments/$id").contains(path))
        assertTrue(get("$path?event=$event").contains("변형별 최소 노출 사용자 수"))
        assertEquals(403, postRaw(http, path, fields).statusCode())
        for ((name, value) in listOf("thresholdPoints" to "0", "minimumUsers" to "0", "controlVariant" to "missing",
                "eventName" to "paid", "recipient" to " ")) {
            assertEquals(400, post(path, fields + (name to value)).statusCode())
        }
        assertEquals(302, post(path, fields).statusCode())
        assertEquals(409, post(path, fields).statusCode())
        service.startExperiment(id)
        fun show(variant: String, user: Int) = impressions.save(ImpressionLogEntity(experimentKey = key,
            variant = variant, userId = "$variant-$user"))
        fun eventFor(shown: ImpressionLogEntity, variant: String = shown.variant, name: String = event) =
            conversions.save(ConversionLogEntity(experimentKey = key, variant = variant, userId = shown.userId,
                impressionId = shown.id!!, eventName = name))
        val control = (1..3).map { show("A", it) }
        val treatment = (1..4).map { show("B", it) }
        eventFor(control.first())
        eventFor(treatment.first())
        eventFor(treatment.first()) // Repeated failures by the same user count once.
        eventFor(treatment.last(), name = "cancel")
        eventFor(control.last(), "B") // Does not match the linked exposure variant.
        eventFor(treatment[1])
        guardrails.check(id)
        assertTrue(guardrailAlerts.findAll().isEmpty())
        show("A", 4)
        assertFalse(guardrails.pause(id, -1L, experiments.findById(id).orElseThrow().editVersion))
        assertTrue(guardrailAlerts.findAll().isEmpty())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val runs = (1..2).map { pool.submit { guardrails.check(id) } }
            runs.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
        val first = guardrailAlerts.findAll().single()
        assertEquals(listOf(1L, 4L, 2L, 4L), listOf(first.controlUsers, first.controlExposed, first.variantUsers, first.variantExposed))
        assertEquals(ExperimentStatus.ACTIVE, experiments.findByKey(key)!!.status)
        assertTrue(get(path).contains("payment-team"))
        val firstPause = "$path/alerts/${first.id}/pause"
        val version = editVersion(get(path))
        eventFor(control[1]) // Recovered between the screen render and the manual action.
        assertEquals(400, post(firstPause, mapOf("editVersion" to version)).statusCode())
        guardrails.check(id)
        assertNotNull(guardrailAlerts.findById(first.id!!).orElseThrow().closedAt)
        assertEquals(ExperimentStatus.ACTIVE, experiments.findByKey(key)!!.status)

        eventFor(treatment[2])
        guardrails.check(id)
        val second = guardrailAlerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).single()
        assertNotEquals(first.id, second.id)
        val pause = "$path/alerts/${second.id}/pause"
        assertEquals(400, post(firstPause, mapOf("editVersion" to version)).statusCode())
        assertEquals(409, post(pause, mapOf("editVersion" to "-1")).statusCode())
        assertEquals(403, postRaw(http, pause, mapOf("editVersion" to version)).statusCode())
        assertEquals(302, post(pause, mapOf("editVersion" to version)).statusCode())
        assertEquals(ExperimentStatus.PAUSED, experiments.findByKey(key)!!.status)
        assertEquals("admin", changes.findAll().single { it.action == "PAUSE" }.actor)
        assertTrue(get(path).contains("운영자 일시중지"))
        assertEquals(409, post(pause, mapOf("editVersion" to version)).statusCode())
    }

    @Test
    fun `notification is durably retried with the same recipient and idempotency key across rule edits`() {
        val exp = service.createExperiment(ExperimentCreateDto("guardrail-delivery", "", "goal",
            listOf(VariantDto("A", 50), VariantDto("B", 50)), guardrailEventNames = setOf("error")))
        val id = exp.id!!
        val initial = GuardrailRuleInput("error", "A", 1, java.math.BigDecimal.ONE, "checkout-oncall", true, -1)
        guardrails.configure(id, initial)
        service.startExperiment(id)
        impressions.save(ImpressionLogEntity(experimentKey = exp.key, variant = "A", userId = "1"))
        val shown = impressions.save(ImpressionLogEntity(experimentKey = exp.key, variant = "B", userId = "2"))
        conversions.save(ConversionLogEntity(experimentKey = exp.key, variant = "B", userId = "2", eventName = "error", impressionId = shown.id!!))
        guardrails.check(id)
        val alert = guardrailAlerts.findAll().single()
        val rule = guardrailRules.findByExperimentIdAndEventName(id, "error")!!
        guardrails.configure(id, initial.copy(recipient = "new-owner", enabled = false, version = rule.version))
        assertTrue(guardrailRules.monitoredExperiments().isEmpty())

        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val firstReceived = CountDownLatch(1)
        val reply = CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/notify") { exchange ->
            exchange.use {
                requests.add(it.requestHeaders.getFirst("Idempotency-Key") to it.requestBody.bufferedReader().readText())
                if (requests.size == 1) {
                    firstReceived.countDown()
                    reply.await(10, TimeUnit.SECONDS)
                }
                it.sendResponseHeaders(if (requests.size == 1) 503 else 204, -1)
            }
        }
        server.start()
        try {
            val webhook = GuardrailWebhook("http://127.0.0.1:${server.address.port}/notify", "")
            val sender = GuardrailNotifications(guardrailRules, guardrailAlerts, guardrails, webhook, transactions, true)
            val now = LocalDateTime.now(ZoneOffset.UTC)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val pending = executor.submit { sender.deliverDue(now) }
                assertTrue(firstReceived.await(5, TimeUnit.SECONDS))
                GuardrailNotifications(guardrailRules, guardrailAlerts, guardrails, webhook, transactions, true).deliverDue(now)
                reply.countDown()
                pending.get(5, TimeUnit.SECONDS)
                assertEquals(1, requests.size)
            } finally {
                reply.countDown()
                executor.shutdownNow()
            }
            val failed = guardrailAlerts.findById(alert.id!!).orElseThrow()
            assertNull(failed.deliveredAt)
            assertEquals(1, failed.attempts)
            sender.deliverDue(now)
            assertEquals(1, requests.size)
            sender.deliverDue(failed.nextAttemptAt.plusSeconds(1))
            sender.deliverDue(failed.nextAttemptAt.plusMinutes(2))
            assertEquals(2, requests.size)
            assertEquals(requests[0], requests[1])
            assertEquals("prism-guardrail-default.development.default-${alert.id}", requests[0].first)
            val payload = ObjectMapper().readTree(requests[0].second)
            assertEquals("checkout-oncall", payload.path("recipient").asText())
            assertEquals("error", payload.path("eventName").asText())
            assertEquals(1L, payload.path("variantUsers").asLong())
            assertNotNull(guardrailAlerts.findById(alert.id!!).orElseThrow().deliveredAt)

            val slack = GuardrailWebhook("http://127.0.0.1:${server.address.port}/notify", "", "slack", "https://admin.example/prism/")
            assertFalse(slack.acceptsRecipient("<!channel>"))
            assertTrue(slack.acceptsRecipient("U123ABC"))
            val disabled = guardrailRules.findByExperimentIdAndEventName(id, "error")!!
            guardrails.configure(id, initial.copy(recipient = "U123ABC", version = disabled.version))
            guardrails.check(id)
            val reopened = guardrailAlerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).single()
            GuardrailNotifications(guardrailRules, guardrailAlerts, guardrails, slack, transactions, true).deliverDue()
            assertEquals(3, requests.size)
            val message = ObjectMapper().readTree(requests.last().second)
            assertTrue(message.path("text").asText().contains("<@U123ABC>"))
            assertTrue(message.path("blocks")[0].path("text").path("text").asText()
                .contains("https://admin.example/prism/admin/experiments/$id/guardrails?alertId=${reopened.id}#alert-${reopened.id}"))
            assertEquals("plain_text", message.path("blocks")[1].path("text").path("type").asText())
        } finally { server.stop(0) }
    }


    @Test
    fun `feature releases require separate review preserve previous settings and only roll back the current owner`() {
        val feature = "release.checkout"
        features.register(feature, "Checkout", """{"layout":{"default":"standard"}}""")
        fun create(key: String, layout: String) = service.createExperiment(ExperimentCreateDto(key, "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50, """{"layout":"$layout"}""")), featureKey = feature))
        val first = create("first-release", "compact")
        val second = create("second-release", "wide")
        val firstPath = "/admin/experiments/${first.id}"
        val secondPath = "/admin/experiments/${second.id}"
        fun form(html: String, choice: String, ending: Boolean = false) = mapOf(
            "choice" to choice, "endNow" to ending.toString(), "editVersion" to editVersion(html),
            "releaseVersion" to Regex("""name="releaseVersion"[^>]*value="([0-9]+)"""").find(html)!!.groupValues[1])
        fun submit(path: String, fields: Map<String, String>, expected: Int) {
            val response = post("$path/release", fields)
            assertEquals(expected, response.statusCode(), response.body())
        }
        fun current() = features.definition(feature)

        fun collect(experiment: ExperimentEntity) {
            for (variant in listOf("A", "B")) repeat(20) { i ->
                val bought = i < if (variant == "A") 5 else 15
                funnelEvent(experiment, "$variant-$i", if (bought) "purchase" else "cart", funnelStart, variant)
            }
        }
        val variant = first.variants.last().id.toString()
        val draft = get("$firstPath/end")
        assertFalse(draft.contains("B 채택"))
        submit(firstPath, form(draft, variant, true), 400)
        assertEquals(ExperimentStatus.DRAFT, experiments.findByKey(first.key)!!.status)
        service.startExperiment(first.id!!)
        val end = get("$firstPath/end")
        submit(firstPath, form(end, variant, true), 400)
        assertEquals(ExperimentStatus.ACTIVE, experiments.findByKey(first.key)!!.status)
        assertNull(current().liveSettingsJson)
        collect(first)
        submit(firstPath, form(end, "DEFER", true), 302)
        val result = get(firstPath)
        assertTrue(result.contains("채택 검토 가능"), result)
        assertTrue(result.contains("50.00%p") && result.contains("200.00%"))
        val chooseFirst = form(result, variant)
        assertEquals(403, postRaw(http, "$firstPath/release", chooseFirst).statusCode())
        submit(firstPath, chooseFirst + ("choice" to second.variants.last().id.toString()), 400)
        submit(firstPath, chooseFirst, 302)
        submit(firstPath, chooseFirst, 409)
        assertEquals(ExperimentStatus.ENDED, experiments.findByKey(first.key)!!.status)
        assertTrue(changes.findAll().single { it.action == "RELEASE_ADOPT" }.afterSnapshot!!.contains("releaseEvidence"))
        assertEquals(first.id, current().liveExperimentId)
        assertEquals("""{"layout":"compact"}""", current().liveSettingsJson)
        val adoption = changes.findAll().single { it.action == "RELEASE_ADOPT" }
        assertEquals("admin", adoption.actor)
        val review = ObjectMapper().readTree(adoption.afterSnapshot).path("releaseEvidence").path("review")
        assertEquals("PASS", review.path("srm").asText())
        assertEquals(50.0, review.path("rows").last().path("difference").asDouble())
        val fresh = service.createExperiment(ExperimentCreateDto("live-control", "", "purchase",
            listOf(VariantDto("excluded", 0), VariantDto("base", 50), VariantDto("new", 50, """{"layout":"wide"}""")),
            featureKey = feature))
        assertEquals("""{"layout":"standard"}""", fresh.variants.first().settingsJson)
        assertEquals(current().liveSettingsJson, fresh.variants[1].settingsJson)
        val freshPage = get("/admin/experiments/${fresh.id}/preflight")
        assertTrue(freshPage.contains("현재 운영값 일치"))
        val mismatch = get("$secondPath/preflight")
        assertTrue(mismatch.contains("현재 운영값 불일치") && mismatch.contains("compact") && mismatch.contains("standard"))
        val oldRollback = form(get(firstPath), "ROLLBACK")

        service.startExperiment(second.id!!)
        collect(second)
        submit(secondPath, form(get("$secondPath/end"), "DEFER", true), 302)
        submit(secondPath, form(get(secondPath), "KEEP"), 302)
        assertEquals(ReleaseDecision.KEEP, experiments.findByKey(second.key)!!.releaseDecision)
        assertEquals(first.id, current().liveExperimentId)
        submit(secondPath, form(get(secondPath), second.variants.last().id.toString()), 302)
        assertEquals("""{"layout":"wide"}""", current().liveSettingsJson)
        assertTrue(get("/admin/features").contains("$secondPath#feature-release"))
        assertEquals(409, post("/admin/experiments/${fresh.id}/start", mapOf("editVersion" to editVersion(freshPage),
            "reviewed" to "true", "launchVersion" to launchVersion(freshPage))).statusCode())
        submit(firstPath, oldRollback, 409)
        submit(firstPath, oldRollback + ("releaseVersion" to current().releaseVersion.toString()), 400)
        submit(secondPath, form(get(secondPath), "ROLLBACK"), 302)
        assertEquals(first.id, current().liveExperimentId)
        assertEquals("""{"layout":"compact"}""", current().liveSettingsJson)
        submit(firstPath, form(get(firstPath), "ROLLBACK"), 302)
        assertNull(current().liveSettingsJson)
        assertNull(current().liveExperimentId)
        assertEquals(80L, impressions.count())
    }

    @Test
    fun `starting a reviewed draft checks version and insufficient conversions require an audited explanation`() {
        val key = "release.manual"
        features.register(key, "Checkout", """{"label":{"default":"a"}}""")
        val exp = service.createExperiment(ExperimentCreateDto("reviewed", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50, """{"label":"b"}""")), featureKey = key))
        val path = "/admin/experiments/${exp.id}"
        val version = editVersion(get("$path/preflight"))
        val start = mapOf("editVersion" to version, "reviewed" to "true", "launchVersion" to launchVersion(get("$path/preflight")))
        assertEquals(400, post("$path/start", start - "reviewed").statusCode())
        assertEquals(302, post("$path/start", start).statusCode())
        assertEquals(409, post("$path/start", start).statusCode())
        for (variant in listOf("A", "B")) repeat(10) { i ->
            funnelEvent(exp, "$variant-$i", if (i == 0) "purchase" else "cart", funnelStart, variant)
        }
        service.endExperiment(exp.id!!, experiments.findByKey(exp.key)!!.editVersion)
        val page = get(path)
        assertTrue(page.contains("긴급 변경만 가능"))
        val choice = mapOf("choice" to exp.variants.last().id.toString(), "editVersion" to editVersion(page),
            "releaseVersion" to features.definition(key).releaseVersion.toString())
        for (reason in listOf("", "  ", "a".repeat(501))) {
            assertEquals(400, post("$path/release", choice + ("exceptionReason" to reason)).statusCode())
        }
        val reason = "긴급 결제 화면 오류 대응"
        assertEquals(302, post("$path/release", choice + ("exceptionReason" to reason)).statusCode())
        val adoption = changes.findAll().single { it.action == "RELEASE_ADOPT" }
        assertEquals(reason, ObjectMapper().readTree(adoption.afterSnapshot).path("releaseEvidence").path("exceptionReason").asText())
    }

    @Test
    fun `ended release rejects missing exposures and rechecks guardrails even after alerts close`() {
        val key = "release.safety"
        features.register(key, "Test", """{"label":{"default":"a"}}""")
        val exp = service.createExperiment(ExperimentCreateDto("guarded-release", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50, """{"label":"b"}"""), VariantDto("C", 0)),
            guardrailEventNames = setOf("failure"), featureKey = key))
        val id = exp.id!!
        val path = "/admin/experiments/$id"
        guardrails.configure(id, GuardrailRuleInput("failure", "A", 5, 10.toBigDecimal(), "owner", true, -1))
        service.startExperiment(id)
        service.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        val page = get(path)
        assertTrue(page.contains("기록된 노출이 없습니다."), page)
        val fields = mapOf("editVersion" to editVersion(page), "releaseVersion" to features.definition(key).releaseVersion.toString(),
            "choice" to exp.variants[1].id.toString(), "exceptionReason" to "override")
        assertEquals(400, post("$path/release", fields).statusCode())
        for (variant in listOf("A", "B")) repeat(10) { i ->
            funnelEvent(exp, "$variant-$i", if (i < 5) "purchase" else "cart", funnelStart, variant)
        }
        assertTrue(get(path).contains("채택 검토 가능"))
        assertEquals(400, post("$path/release", fields + ("choice" to exp.variants.last().id.toString())).statusCode())
        funnelEvent(exp, "B-0", "failure", funnelStart, "B")
        assertEquals(400, post("$path/release", fields).statusCode())
        assertTrue(get(path).contains("failure 악화 기준 도달"))
        assertNull(features.definition(key).liveExperimentId)
    }

    @Test
    fun `locked visual preview renders persisted variants after a rejected edit`() {
        val key = "checkout.locked"
        features.register(key, "Title", """{"title":{"default":"default-title","visual":"heading"}}""")
        val exp = service.createExperiment(ExperimentCreateDto("locked-visual", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50, """{"title":"saved-title"}""")), featureKey = key))
        service.startExperiment(exp.id!!)
        val path = "/admin/experiments/${exp.id}"
        val fields = mapOf("key" to exp.key, "status" to "ACTIVE", "goalEventName" to "purchase",
            "featureKey" to key, "variants[0].name" to "A", "variants[0].weight" to "50",
            "variants[1].name" to "B", "variants[1].weight" to "50",
            "variants[1].settingsJson" to """{"title":"rejected-title"}""")
        val rejected = post(path, fields)
        assertEquals(400, rejected.statusCode())
        assertTrue(rejected.body().contains("잠긴 실험"))
        assertTrue(rejected.body().contains("saved-title"))
        assertFalse(rejected.body().contains("rejected-title"))
        val stale = post(path, fields + mapOf("editVersion" to "0", "featureKey" to ""))
        assertEquals(409, stale.statusCode())
        assertTrue(stale.body().contains("saved-title"))
        assertTrue(stale.body().contains("name=\"featureKey\" value=\"$key\""))
        assertFalse(stale.body().contains("rejected-title"))
    }

    @Test
    fun `feature settings validate before save and a stable key can be reused after pausing`() {
        val key = "checkout.summary"
        val schema = """{"layout":{"default":"standard","options":["standard","compact"]},"showSummary":{"default":true}}"""
        assertEquals(302, post("/admin/features", mapOf("key" to key, "description" to "Checkout", "parameters" to schema)).statusCode())
        val registration = get("/admin/features")
        assertTrue(registration.contains("id=\"start-feature-experiment\""))
        assertTrue(registration.contains("/admin/experiments/new?featureKey=$key"))
        val selected = get("/admin/experiments/new?featureKey=$key")
        assertTrue(Regex("""<option[^>]*value="${Regex.escape(key)}"[^>]*selected""").containsMatchIn(selected))
        assertTrue(selected.contains("value=\"A\"") && selected.contains("value=\"B\""))
        for (query in listOf("featureKey=unknown", "featureKey=$key&copyFrom=1")) {
            val request = HttpRequest.newBuilder(uri("/admin/experiments/new?$query")).GET().build()
            assertEquals(400, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
        }
        assertEquals(400, post("/admin/features", mapOf("key" to key, "description" to "Other", "parameters" to schema)).statusCode())
        val fields = mapOf("featureKey" to key, "goalEventName" to "purchase",
            "variants[0].name" to "A", "variants[0].weight" to "50",
            "variants[1].name" to "B", "variants[1].weight" to "50",
            "variants[1].settingsJson" to """{"layout":"compact"}""")
        val preview = http.send(HttpRequest.newBuilder(uri("/admin/features/preview"))
            .header("X-CSRF-TOKEN", csrf(get("/admin/experiments/new")))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"featureKey":"$key","variants":[{"name":"A","settingsJson":""}]}"""))
            .build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, preview.statusCode(), preview.body())
        assertEquals("standard", ObjectMapper().readTree(preview.body()).get(0).path("values").path("layout").asText())
        assertEquals(0L, experiments.count())

        assertEquals(400, post("/admin/experiments", fields + ("key" to "invalid-settings") +
            ("variants[1].settingsJson" to """{"layout":"unknown"}""")).statusCode())
        assertEquals(302, post("/admin/experiments", fields + ("key" to "first-settings")).statusCode())
        assertEquals(302, post("/admin/experiments", fields + ("key" to "second-settings")).statusCode())
        val first = get("/admin/experiments?keyword=first-settings")
        assertTrue(first.contains("first-settings"))
        val firstId = requireNotNull(experiments.findByKey("first-settings")?.id)
        val secondId = requireNotNull(experiments.findByKey("second-settings")?.id)
        assertTrue(get("/admin/experiments/$firstId/edit").contains("compact"))
        val guide = get("/admin/experiments/$firstId/integration")
        assertTrue(guide.contains("evaluateFeature"))
        assertTrue(guide.contains("recordFeatureExposure"))
        assertTrue(guide.contains("usePrismExposure") && guide.contains("@silbaram/prism"))
        assertTrue(guide.contains("converted = decision") && guide.contains("PRISM_CLIENT_API_KEY"))
        service.startExperiment(firstId)
        assertThrows(IllegalArgumentException::class.java) { service.startExperiment(secondId) }
        assertEquals(400, post("/admin/experiments/$firstId", fields + ("key" to "first-settings") + ("status" to "ACTIVE") +
            ("variants[1].settingsJson" to """{"layout":"standard"}""")).statusCode())
        service.pauseExperiment(firstId)
        service.startExperiment(secondId)
        assertThrows(IllegalArgumentException::class.java) { service.startExperiment(firstId) }
    }

    @Test
    fun `guardrail monitoring is distinct from collection and invalidates previous launch reviews`() {
        val exp = service.createExperiment(ExperimentCreateDto("watch-check", "", "purchase",
            listOf(VariantDto("A", 50), VariantDto("B", 50)), guardrailEventNames = setOf("error", "refund")))
        val path = "/admin/experiments/${exp.id}"
        fun page() = get("$path/preflight")
        fun start(html: String) = post("$path/start", mapOf("editVersion" to editVersion(html),
            "reviewed" to "true", "launchVersion" to launchVersion(html))).statusCode()
        val before = page()
        assertTrue(before.contains("감시 규칙 0/2") && before.contains("집계만") && before.contains("웹훅 미연결"))
        val rule = GuardrailRuleInput("error", "A", 30, java.math.BigDecimal("1.50"), "owner", true, -1)
        guardrails.configure(exp.id!!, rule)
        assertEquals(409, start(before))
        val partial = page()
        assertTrue(partial.contains("감시 규칙 1/2") && partial.contains("owner"))
        guardrails.configure(exp.id!!, rule.copy(eventName = "refund"))
        val full = page()
        assertTrue(full.contains("감시 규칙 2/2") && full.contains("자동 점검 꺼짐") && full.contains("외부 알림 미설정"))
        guardrails.configure(exp.id!!, rule.copy(version = 0, minimumUsers = 50))
        assertEquals(409, start(full))
        assertEquals(302, start(page()))
    }

    @Test
    fun `preflight compares effective settings and checks attributable QA evidence without modifying the draft`() {
        val key = "preflight-checkout"
        val goal = "preflight_purchase"
        val feature = "preflight.checkout"
        features.register(feature, "Checkout", """{"layout":{"default":"standard","options":["standard","compact"]}}""")
        val a = VariantDto("A", 50)
        val b = VariantDto("B", 50, """{"layout":"standard"}""")
        val disabled = VariantDto("disabled", 0, """{"layout":"compact"}""")
        val experiment = service.createExperiment(ExperimentCreateDto(key, "", goal, listOf(a, b, disabled), featureKey = feature))
        val id = requireNotNull(experiment.id)
        val detail = "/admin/experiments/$id"
        val path = "$detail/preflight"
        fun qaRow(html: String, variant: String): String =
            requireNotNull(Regex("""<li data-qa-variant="${Regex.escape(variant)}">(.*?)</li>""", RegexOption.DOT_MATCHES_ALL)
                .find(html)).groupValues[1]
        val isoTimes = """<time datetime="\d{4}-\d{2}-\d{2}T\d{2}:\d{2}[^"]*Z">""".toRegex()

        assertTrue(get(detail).contains("실험 시작 전 점검"))
        assertTrue(get("$detail/edit").contains("실험 시작 전 점검"))

        val initial = get("$path?listKeyword=checkout")
        assertTrue(initial.contains("같은 값을 공유하는 변형 A, B"))
        assertTrue(initial.contains("목표 이벤트의 귀속된 수집 기록이 없습니다"))
        assertTrue(initial.contains("만료되지 않은 QA 배정"))
        assertTrue(initial.contains("기준 전환율과 최소 검출 효과"))
        assertTrue(initial.contains("다음 조치"))
        val actionLinks = Regex("""href="#preflight-([A-Z_]+)"""")
        assertEquals(listOf("VARIANTS", "GOAL_EVENT", "SAMPLE_DESIGN", "QA"),
            actionLinks.findAll(initial).map { it.groupValues[1] }.toList())
        assertTrue(initial.contains("$detail/analysis#sample-design-inputs"))
        assertTrue(initial.contains("$detail?listKeyword=checkout"))
        assertTrue(initial.contains("변형별 QA 진단"))
        assertTrue(qaRow(initial, "A").contains("QA 배정 필요"))
        assertTrue(qaRow(initial, "B").contains("0명"))
        assertFalse(initial.contains("data-qa-variant=\"disabled\""))
        assertEquals(403, postRaw(http, path, emptyMap()).statusCode())

        service.updateExperiment(id, experiments.findById(id).orElseThrow().editVersion, ExperimentUpdateDto(key, "", goal, ExperimentStatus.DRAFT,
            listOf(a, b.copy(settingsJson = """{"layout":"compact"}"""), disabled), featureKey = feature))
        val plan = post("$detail/analysis/plan", mapOf("controlVariant" to "A", "sampleDesignEnabled" to "true",
            "hypothesis" to "A more compact checkout improves purchases", "baselinePercent" to "10",
            "effectPoints" to "1", "dailyUsers" to "200", "minimumDays" to "7"))
        assertEquals(302, plan.statusCode(), plan.body())
        assertTrue(get("/admin/experiments").contains("최저 변형 표본 달성률"))

        fun record(experimentKey: String, variant: String, user: String, timestamp: LocalDateTime) {
            val exposure = impressions.save(ImpressionLogEntity(experimentKey = experimentKey, variant = variant, userId = user, timestamp = timestamp))
            conversions.save(ConversionLogEntity(experimentKey = experimentKey, variant = variant, userId = user, eventName = goal,
                impressionId = exposure.id!!, timestamp = timestamp.plusSeconds(1)))
        }

        val now = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        record("older-checkout", "A", "other-user", now.minusDays(31))
        val past = get(path)
        assertTrue(past.contains("과거 수집 이력이 있습니다"))
        assertTrue(past.contains("필요 표본 수와 운영 기간이 분석 계획에 고정돼 있습니다"))
        assertTrue(past.contains("양수 비중의 변형에 서로 다른 값이 전달됩니다"))

        qaService.create(id, QaAssignmentInput("qa-a", "A", now.plusDays(1)))
        qaService.create(id, QaAssignmentInput("qa-b", "B", now.plusDays(1)))
        qaAssignments.save(QaAssignmentEntity(experiment = experiment, userId = "expired-b", variant = "B", expiresAt = now.minusDays(1)))
        record(key, "A", "qa-a", now.minusHours(1))
        record(key, "B", "expired-b", now.minusDays(2))
        record(key, "A", "qa-b", now.minusHours(1))
        record("other-checkout", "B", "qa-b", now.minusHours(1))
        val exposures = """data-qa-exposure(?:="[^"]*")?>([^<]+)""".toRegex()
        val converted = """data-qa-conversion(?:="[^"]*")?>([^<]+)""".toRegex()
        val ordinaryLogs = get(path)
        assertEquals("0/2개 변형", exposures.find(ordinaryLogs)?.groupValues?.get(1))
        assertEquals("0/2개 변형", converted.find(ordinaryLogs)?.groupValues?.get(1))
        assertTrue(qaRow(ordinaryLogs, "B").contains("노출 미수집"))
        assertTrue(qaRow(ordinaryLogs, "B").contains("1명"))
        assertFalse(qaRow(ordinaryLogs, "B").contains("<time"))
        assertTrue(ordinaryLogs.contains("$detail/integration#qa-preview"))
        val qaGuide = get("$detail/integration")
        assertTrue(qaGuide.contains("prism.evaluateQa"))
        assertTrue(qaGuide.contains("""href="$path""""))

        val aPreview = qaPreview.preview(QaPreviewRequest("qa-a", key))
        qaPreview.recordExposure(aPreview.exposure)
        qaPreview.recordConversion(QaConversionRequest(key, aPreview.exposure.id, goal))
        val partial = get(path)
        assertTrue(partial.contains("최근 30일 내 이 목표 이벤트의 수집 이력이 있습니다"))
        assertEquals("1/2개 변형", exposures.find(partial)?.groupValues?.get(1))
        assertEquals("1/2개 변형", converted.find(partial)?.groupValues?.get(1))
        assertTrue(qaRow(partial, "A").contains("노출·전환 확인"))
        assertEquals(2, isoTimes.findAll(qaRow(partial, "A")).count())
        assertFalse(partial.contains("qa-a"))

        val bPreview = qaPreview.preview(QaPreviewRequest("qa-b", key))
        qaPreview.recordExposure(bPreview.exposure)
        val unlinked = get(path)
        assertEquals("2/2개 변형", exposures.find(unlinked)?.groupValues?.get(1))
        assertEquals("1/2개 변형", converted.find(unlinked)?.groupValues?.get(1))
        assertTrue(qaRow(unlinked, "B").contains("목표 전환 미수집"))
        assertEquals(1, isoTimes.findAll(qaRow(unlinked, "B")).count())
        qaPreview.recordConversion(QaConversionRequest(key, bPreview.exposure.id, goal))
        val completed = get(path)
        assertTrue(completed.contains("<strong>4/4</strong>"))
        assertTrue(completed.contains("추가 확인할 항목이 없습니다."))
        assertFalse(actionLinks.containsMatchIn(completed))
        assertEquals("2/2개 변형", converted.find(completed)?.groupValues?.get(1))
        assertEquals(ExperimentStatus.DRAFT, experiments.findById(id).orElseThrow().status)

        val bAssignment = requireNotNull(qaAssignments.findByExperimentIdAndUserId(id, "qa-b"))
        qaService.update(id, requireNotNull(bAssignment.id), requireNotNull(bAssignment.version),
            QaAssignmentInput("qa-b", "B", now.plusDays(2)))
        val revised = get(path)
        assertEquals("1/2개 변형", exposures.find(revised)?.groupValues?.get(1))
        assertEquals("1/2개 변형", converted.find(revised)?.groupValues?.get(1))
        assertTrue(qaRow(revised, "B").contains("노출 미수집"))
        assertFalse(qaRow(revised, "B").contains("<time"))

        service.startExperiment(id)
        val active = http.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(409, active.statusCode())
        assertFalse(get(detail).contains("실험 시작 전 점검"))
    }

    @Test
    fun `preflight shows QA exposure while the goal conversion is pending`() {
        val experiment = experiments.save(ExperimentEntity(key = "preflight-pending", description = "", goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "A", weight = 100))
        })
        val id = requireNotNull(experiment.id)
        qaService.create(id, QaAssignmentInput("pending-qa", "A", LocalDateTime.now(ZoneOffset.UTC).withNano(0).plusDays(1)))
        val preview = qaPreview.preview(QaPreviewRequest("pending-qa", experiment.key))
        qaPreview.recordExposure(preview.exposure)
        val page = get("/admin/experiments/$id/preflight")
        assertTrue(page.contains("data-qa-stage=\"CONVERSION_PENDING\">목표 전환 미수집"))
        assertTrue(page.contains(">1/1개 변형</span>"))
        assertTrue(page.contains("aria-label=\"QA 목표 전환이 확인된 변형\""))
    }

    @Test
    fun `preflight shows delayed QA conversions and distinguishes QA from production goal evidence`() {
        val goal = "preflight_new_goal"
        val experiment = experiments.save(ExperimentEntity(key = "preflight-delayed-goal", description = "", goalEventName = goal).apply {
            addVariant(VariantEntity(name = "A", weight = 100))
        })
        val id = requireNotNull(experiment.id)
        val path = "/admin/experiments/$id/preflight"
        val now = LocalDateTime.now(ZoneOffset.UTC).withNano(0)
        qaService.create(id, QaAssignmentInput("delayed-qa", "A", now.plusDays(1)))
        val old = qaPreview.preview(QaPreviewRequest("delayed-qa", experiment.key)).exposure
        val assignment = qaAssignments.findById(old.assignmentId).orElseThrow()
        qaExposures.save(QaExposureEntity(old.id, assignment, old.assignmentVersion, experiment.variants.single(),
            goal, now.minusDays(31)))
        val exposures = """data-qa-exposure(?:="[^"]*")?>([^<]+)""".toRegex()
        val conversions = """data-qa-conversion(?:="[^"]*")?>([^<]+)""".toRegex()

        val initial = get(path)
        assertTrue(initial.contains("SDK에서 보내는 이름을 확인하세요."))
        qaPreview.recordConversion(QaConversionRequest(experiment.key, old.id, goal))

        val delayed = get(path)
        val convertedAt = requireNotNull(qaExposures.findById(old.id).orElseThrow().convertedAt)
        assertEquals("0/1개 변형", exposures.find(delayed)?.groupValues?.get(1))
        assertEquals("1/1개 변형", conversions.find(delayed)?.groupValues?.get(1))
        assertTrue(delayed.contains("datetime=\"${convertedAt}Z\""))
        assertTrue(delayed.contains("운영 수집 이력 없음 · QA 전환 확인됨"))
        assertFalse(delayed.contains("SDK에서 보내는 이름을 확인하세요."))

        val fresh = qaPreview.preview(QaPreviewRequest("delayed-qa", experiment.key)).exposure
        qaPreview.recordExposure(fresh)
        val unpaired = get(path)
        assertEquals("1/1개 변형", exposures.find(unpaired)?.groupValues?.get(1))
        assertEquals("1/1개 변형", conversions.find(unpaired)?.groupValues?.get(1))
        val completed = """data-qa-completed(?:="[^"]*")?>([^<]+)""".toRegex()
        assertEquals("0/1개 변형", completed.find(unpaired)?.groupValues?.get(1))
        assertTrue(unpaired.contains("최근 QA 노출로 목표 행동을 다시 실행하세요."))
        assertTrue(unpaired.contains("data-qa-stage=\"RECENT_EXPOSURE_CONVERSION_PENDING\">최근 노출의 전환 필요"))

        qaPreview.recordConversion(QaConversionRequest(experiment.key, fresh.id, goal))
        val complete = get(path)
        assertEquals("1/1개 변형", completed.find(complete)?.groupValues?.get(1))
        assertTrue(complete.contains("data-qa-stage=\"COMPLETE\">노출·전환 확인"))
        assertTrue(complete.contains("운영 수집 이력 없음 · QA 전환 확인됨"))
    }

    @Test
    fun `result explanation rechecks guardrail harm after termination and uses the first active control`() {
        val exp = service.createExperiment(ExperimentCreateDto("guarded-insight", "", "purchase",
            listOf(VariantDto("disabled", 0), VariantDto("A", 50), VariantDto("B", 50)),
            guardrailEventNames = setOf("failed")))
        val id = exp.id!!
        guardrails.configure(id, GuardrailRuleInput("failed", "A", 5, 10.toBigDecimal(), "owner", true, -1))
        service.startExperiment(id)
        for (variant in listOf("A", "B")) repeat(10) { n ->
            val user = "$variant-$n"
            val exposure = impressions.save(ImpressionLogEntity(experimentKey = exp.key, variant = variant, userId = user))
            fun event(name: String) = conversions.save(ConversionLogEntity(experimentKey = exp.key,
                variant = variant, userId = user, eventName = name, impressionId = exposure.id!!))
            if (n < 5) event("purchase")
            if (variant == "B" && n < 3) event("failed")
        }
        guardrails.check(id)
        assertEquals(1, guardrailAlerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).size)
        service.endExperiment(id, experiments.findById(id).orElseThrow().editVersion)
        assertTrue(guardrailAlerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id).isEmpty())
        val detail = "/admin/experiments/$id"
        assertEquals(302, post("$detail/explanation", emptyMap()).statusCode())
        val panel = get(detail).substringAfter("data-explanation-ready").substringBefore("</section>")
        assertTrue("판단 보류" in panel && "B · failed 악화 기준 도달" in panel, panel)
        assertFalse("전환율 전체 검정 · p" in panel)
        assertTrue("A · 대조군" in panel && "disabled · 대조군" !in panel)
    }

    @Test
    fun `result explanation preserves the experiment return link and shows local judgement on request`() {
        val experiment = experiments.save(ExperimentEntity(key = "explanation", description = "", goalEventName = "purchase",
            status = ExperimentStatus.ACTIVE).apply {
            addVariant(VariantEntity(name = "A", weight = 50)); addVariant(VariantEntity(name = "B", weight = 50))
        })
        impressions.saveAll((1..22).map { ImpressionLogEntity(experimentKey = experiment.key,
            variant = if (it <= 20) "A" else "B", userId = "explanation-$it") })
        val detail = "/admin/experiments/${experiment.id}"
        val postPath = "$detail/explanation?listKeyword=explanation&listStatus=ACTIVE"
        assertFalse(get(detail).contains("Prism 기본 해설"))
        assertEquals(403, postRaw(http, postPath, emptyMap()).statusCode())
        val response = post(postPath, emptyMap())
        assertEquals(302, response.statusCode(), response.body())
        val next = URI.create(response.headers().firstValue("Location").orElseThrow())
        assertEquals("experiment-explanation", next.fragment)
        assertEquals("listKeyword=explanation&listStatus=ACTIVE", next.rawQuery)
        val html = get("${next.rawPath}?${next.rawQuery}")
        assertTrue(html.contains("Prism 기본 해설"))
        assertTrue(html.contains("href=\"#experiment-test\""))
        assertTrue(html.contains("판단 보류"))
        assertTrue(html.contains("설정한 변형 가중치와 실제 변형별 노출 인원"))
        assertEquals(ExperimentStatus.ACTIVE, experiments.findById(experiment.id!!).orElseThrow().status)
    }

    @Test
    fun `design draft is a read only preview and sample design opens with the saved hypothesis`() {
        catalog.register("checkout_completed", "결제 완료")
        catalog.register("checkout_failed", "결제 실패")
        val idea = "결제 단계를 줄이면 구매 완료율이 올라간다."
        assertTrue(get("/admin/experiments/new").contains("카탈로그 모드"))
        val previewPath = "/admin/experiments/design-draft"
        val fields = mapOf("idea" to idea, "keyword" to "checkout")
        assertEquals(403, postRaw(http, previewPath, fields).statusCode())
        assertEquals(400, post(previewPath, fields + ("idea" to " "), "application/json").statusCode())
        val response = post(previewPath, fields, "application/json")
        assertEquals(200, response.statusCode(), response.body())
        val draft = ObjectMapper().readTree(response.body())
        assertEquals("LOCAL", draft.path("source").asText())
        assertEquals(idea, draft.path("hypothesis").asText())
        assertTrue(draft.path("goal").isNull)
        val candidates = draft.path("candidates").associateBy { it.path("name").asText() }
        assertEquals(setOf("checkout_completed", "checkout_failed"), candidates.keys)
        assertTrue(candidates.getValue("checkout_completed").path("registered").asBoolean())
        assertFalse(candidates.getValue("checkout_completed").path("collected").asBoolean())
        assertEquals(0L, experiments.count())

        val saved = post("/admin/experiments", mapOf("key" to "checkout-design", "description" to idea,
            "goalEventName" to "checkout_completed", "guardrailEvents" to "checkout_failed",
            "variants[0].name" to "A", "variants[0].weight" to "50", "variants[1].name" to "B", "variants[1].weight" to "50",
            "next" to "sample-design"))
        assertEquals(302, saved.statusCode(), saved.body())
        val location = URI.create(saved.headers().firstValue("Location").orElseThrow())
        assertEquals("sample-design-inputs", location.fragment)
        val samplePage = get(location.rawPath)
        assertTrue(samplePage.contains(idea))
        assertTrue(samplePage.contains("실험을 초안으로 저장하고 가설을 가져왔습니다."))
        assertTrue(samplePage.contains("formaction=\"${location.rawPath}/plan#sample-design-inputs\""))
        val sampleFields = mapOf("controlVariant" to "A", "hypothesis" to idea, "preview" to "true", "outcomeHours" to "24",
            "latenessHours" to "24", "powerPercent" to "80", "minimumDays" to "7")
        assertEquals(400, post(location.rawPath + "/plan", sampleFields).statusCode())
        val estimate = post(location.rawPath + "/plan", sampleFields + mapOf("baselinePercent" to "10",
            "effectPoints" to "2", "dailyUsers" to "1000"))
        assertEquals(200, estimate.statusCode(), estimate.body())
        assertTrue(estimate.body().contains("예상 모집"))
        val experiment = experiments.findByKey("checkout-design")!!
        assertEquals(ExperimentStatus.DRAFT, experiment.status)
        assertFalse(experiment.configurationLocked)
    }

    @Test
    fun `login CSRF viewer authorization and logout are enforced over HTTP`() {
        val detail = "/admin/experiments/${qaExperiment("viewer-end").id}"
        val endPath = "$detail/end"
        val anonymous = HttpClient.newBuilder().cookieHandler(java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)).build()
        fun request(path: String) = anonymous.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(302, request("/admin/experiments").statusCode())
        assertEquals(403, postRaw(anonymous, "/admin/experiments", emptyMap()).statusCode())
        val token = csrf(request("/login").body())
        val failed = postRaw(anonymous, "/login", mapOf("username" to "viewer", "password" to "wrong", "_csrf" to token))
        assertTrue(failed.headers().firstValue("Location").orElse("").contains("error"))
        val login = postRaw(anonymous, "/login", mapOf("username" to "viewer", "password" to "prism-test-password", "_csrf" to csrf(request("/login").body())))
        assertEquals(302, login.statusCode())
        val list = request("/admin/experiments")
        assertEquals(200, list.statusCode())
        assertFalse(list.body().contains("새 실험 만들기"))
        assertEquals(403, request("/admin/experiments/new").statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/guardrails", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/guardrails/alerts/1/pause", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, request(endPath).statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/release", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, request("$detail/preflight").statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/preflight", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertFalse(request(detail).body().contains("실험 시작 전 점검"))
        val viewerGuide = request("$detail/integration")
        assertEquals(200, viewerGuide.statusCode())
        assertTrue(viewerGuide.body().contains("prism.evaluateQa"))
        assertFalse(viewerGuide.body().contains("frontend-brief"))
        assertFalse(request("$detail/integration?checklist=true").body().contains("implementation-checklist"))
        assertEquals(403, postRaw(anonymous, "$detail/integration/checklist",
            mapOf("editVersion" to "0", "checkVersion" to "-1", "_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/integration/brief-version",
            mapOf("editVersion" to "0", "_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/integration/brief-review",
            mapOf("screen" to "주문", "displays" to "[]", "editVersion" to "0", "_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "$detail/integration/ui-suggestions",
            mapOf("screen" to "주문", "editVersion" to "0", "_csrf" to csrf(list.body()))).statusCode())
        assertFalse(viewerGuide.body().contains("""href="$detail/preflight""""))
        assertEquals(403, postRaw(anonymous, endPath, mapOf("confirmed" to "true", "_csrf" to csrf(list.body()))).statusCode())
        assertFalse(request(detail).body().contains("해설 보기"))
        assertEquals(403, postRaw(anonymous, "$detail/explanation", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "/admin/experiments/design-draft",
            mapOf("idea" to "권한 검사", "_csrf" to csrf(list.body()))).statusCode())
        assertEquals(200, request("/admin/population").statusCode())
        assertEquals(200, request("/admin/pipeline").statusCode())
        assertEquals(200, request("/admin/targeting").statusCode())
        assertFalse(request("/admin/targeting").body().contains("id=\"attrName\""))
        assertEquals(403, postRaw(anonymous, "/admin/targeting/attributes", mapOf("name" to "forbidden", "type" to "STRING", "_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "/admin/population/holdout", mapOf("key" to "forbidden", "basisPoints" to "500", "_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(anonymous, "/admin/experiments", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertEquals(403, postRaw(http, "/admin/experiments", emptyMap()).statusCode())
        assertEquals(302, postRaw(anonymous, "/logout", mapOf("_csrf" to csrf(list.body()))).statusCode())
        assertEquals(302, request("/admin/experiments").statusCode())
    }

    @Test
    fun `ending an experiment with invalid weights preserves the recorded configuration`() {
        val experiment = experiments.save(ExperimentEntity(key = "old", description = "", status = ExperimentStatus.ACTIVE, goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "A", weight = 40)); addVariant(VariantEntity(name = "B", weight = 40))
            addTargetingRule(TargetingRuleEntity(expression = ""))
        })
        val endPath = "/admin/experiments/${experiment.id}/end"
        assertEquals(302, post(endPath, endConfirmation(endPath)).statusCode())
        val stopped = experiments.findById(experiment.id!!).orElseThrow()
        assertEquals(ExperimentStatus.ENDED, stopped.status)
        assertTrue(stopped.configurationLocked)
        assertEquals("purchase", stopped.goalEventName)
        val weights = TransactionTemplate(transactions).execute {
            experiments.findById(experiment.id!!).orElseThrow().variants.map { it.weight }
        }
        assertEquals(listOf(40, 40), weights)
        assertTrue(get("/admin/experiments/${experiment.id}").contains("INVALID_DATA"))
        assertEquals(1, changes.findTop50ByExperimentIdOrderByIdDesc(experiment.id!!).size)
    }

    @Test
    fun `SRM and crossover warnings suppress group comparisons in rendered admin`() {
        val experiment = experiments.save(ExperimentEntity(key = "srm", description = "", goalEventName = "purchase",
            status = ExperimentStatus.ENDED, configurationLocked = true).apply {
            addVariant(VariantEntity(name = "A", weight = 50)); addVariant(VariantEntity(name = "B", weight = 50))
            addVariant(VariantEntity(name = "disabled", weight = 0))
        })
        fun expose(variant: String, count: Int) = impressions.saveAll((0 until count).map {
            ImpressionLogEntity(experimentKey = "srm", variant = variant, userId = "$variant-$it")
        })
        val insufficient = get("/admin/experiments/${experiment.id}")
        assertTrue(insufficient.contains("배정 검정에 필요한 표본 부족"))
        val groupA = expose("A", 100)
        val groupB = expose("B", 100)
        conversions.saveAll((groupA.take(10) + groupB.take(30)).map { shown ->
            ConversionLogEntity(experimentKey = shown.experimentKey, variant = shown.variant, userId = shown.userId,
                eventName = "purchase", impressionId = shown.id!!)
        })
        // Repeat rows must not cause SRM or change the user-level conversion test.
        expose("A", 100)
        val balanced = get("/admin/experiments/${experiment.id}")
        assertTrue(balanced.contains("SRM · PASS"))
        assertFalse(balanced.contains("id=\"experiment-srm-notice\""))
        assertTrue(balanced.contains("카이제곱 = 12.5000"))
        expose("A", 300)
        val mismatch = get("/admin/experiments/${experiment.id}")
        assertTrue(mismatch.contains("SRM 경고"))
        assertTrue(mismatch.indexOf("배정 비율 이상") in 0 until mismatch.indexOf("변형별 전환 성과"))
        assertFalse(mismatch.contains("카이제곱 ="))
        impressions.save(ImpressionLogEntity(experimentKey = "srm", variant = "B", userId = "A-0"))
        val crossover = get("/admin/experiments/${experiment.id}")
        assertTrue(crossover.contains("동일 사용자가 여러 변형"))
        assertFalse(crossover.contains("카이제곱 ="))
    }
}
