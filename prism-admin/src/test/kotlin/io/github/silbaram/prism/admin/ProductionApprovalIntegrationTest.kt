package io.github.silbaram.prism.admin

import io.github.silbaram.prism.admin.service.*
import io.github.silbaram.prism.admin.service.dto.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import java.net.CookieManager
import java.net.URI
import java.net.URLEncoder
import java.net.http.*
import java.time.LocalDateTime
import java.time.ZoneOffset

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "prism.project=shop", "prism.admin.binding=shop.production.shop-prod",
    "prism.environment=production", "prism.installation-id=shop-prod", "prism.admin.username=writer", "prism.schedule.enabled=false",
    "prism.admin.password-hash=\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS",
    "prism.admin.approver-username=reviewer",
    "prism.admin.approver-password-hash=\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS",
    "spring.datasource.url=jdbc:h2:mem:approval;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never"
])
class ProductionApprovalIntegrationTest {
    @Autowired lateinit var service: ExperimentService
    @Autowired lateinit var ledger: OrderLedgerService
    @Autowired lateinit var guardrails: GuardrailService
    @Autowired lateinit var features: FeatureDefinitionService
    @Autowired lateinit var experiments: ExperimentRepository
    @Autowired lateinit var requests: ExperimentApprovalRepository
    @Autowired lateinit var impressions: ImpressionLogRepository
    @Autowired lateinit var conversions: ConversionLogRepository
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate

    @Test fun `wrong stage or installation cannot reuse production database`() {
        fun bind(stage: String, id: String, project: String = "shop") =
            io.github.silbaram.prism.infrastructure.persistence.jpa.config.DatabaseEnvironment(jdbc, stage, "", id,
                io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope(project, stage, id))
                .afterSingletonsInstantiated()
        assertThrows(IllegalStateException::class.java) { bind("staging", "shop-prod") }
        assertThrows(IllegalStateException::class.java) { bind("production", "other") }
        assertThrows(IllegalStateException::class.java) { bind("production", "shop-prod", "another") }
        bind("production", "shop-prod")
    }

    private fun uri(path: String) = URI.create("http://localhost:${environment.getProperty("local.server.port")}$path")
    private fun get(client: HttpClient, path: String): String {
        val response = client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body().take(300))
        return response.body()
    }

    private fun submit(client: HttpClient, path: String, fields: Map<String, String>, status: Int = 302) {
        val page = get(client, if (path == "/login") path else "/admin/approvals")
        val token = Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(page)!!.groupValues[1]
        val data = (fields + ("_csrf" to token)).entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, Charsets.UTF_8) + "=" + URLEncoder.encode(v, Charsets.UTF_8)
        }
        val response = client.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(data)).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(status, response.statusCode(), "$path ${response.body().take(300)}")
    }

    @Test fun `team roles isolate review accounts and revoke existing sessions across changes`() {
        val password = "test-user-password"
        fun client() = HttpClient.newBuilder().cookieHandler(CookieManager()).build()
        fun login(http: HttpClient, user: String, secret: String = password) =
            submit(http, "/login", mapOf("username" to user, "password" to secret))
        fun status(http: HttpClient, path: String) = http.send(HttpRequest.newBuilder(uri(path)).GET().build(),
            HttpResponse.BodyHandlers.discarding()).statusCode()
        val page = "/admin/team"
        val teams = "$page/teams"
        val members = "$page/members"
        fun teamId(name: String) = jdbc.queryForObject("SELECT id FROM project_teams WHERE name=?", Long::class.java, name)!!
        client().use { owner -> client().use { reviewer -> client().use { member ->
            login(owner, "writer", "prism-test-password")
            login(reviewer, "reviewer", "prism-test-password")
            assertTrue(get(owner, page).contains("shop"))
            val view = mapOf("name" to "Analytics", "role" to "VIEWER")
            val approve = mapOf("name" to "Safety", "role" to "APPROVER")
            submit(owner, teams, approve, 403)
            submit(reviewer, teams, view, 403)
            submit(owner, teams, view)
            submit(reviewer, teams, approve)
            val team = teamId("Analytics").toString()
            val review = teamId("Safety").toString()
            val add = mapOf("username" to "Analyst", "teamId" to team, "password" to password)
            submit(owner, members, add + ("username" to "REVIEWER"), 400)
            submit(owner, members, add + ("teamId" to review), 403)
            submit(owner, members, add)
            submit(owner, members, add, 400)
            val roster = get(owner, page)
            assertTrue("analyst" in roster && password !in roster && "2b$" !in roster)
            val id = jdbc.queryForObject("SELECT id FROM project_members WHERE username='analyst'", Long::class.java)!!
            login(member, "Analyst")
            assertEquals(200, status(member, "/admin/experiments"))
            for (path in listOf(page, "/admin/experiments/new", "/admin/approvals")) assertEquals(403, status(member, path))
            submit(owner, "$teams/$team", mapOf("version" to "0", "role" to "ADMIN"))
            assertEquals(403, status(member, "/admin/experiments"))
            login(member, "analyst")
            assertEquals(200, status(member, "/admin/experiments/new"))
            assertEquals(403, status(member, page))
            submit(member, teams, view, 403)
            submit(member, "/admin/approvals/99/decision", mapOf("outcome" to "APPROVED"), 403)
            val disable = mapOf("teamId" to team, "version" to "0", "enabled" to "false")
            submit(reviewer, "$members/$id", disable + ("teamId" to review), 403)
            submit(owner, "$members/$id", disable + ("teamId" to review), 403)
            val waiting = requests.save(ExperimentApproval(experimentId = 999, experimentKey = "team-request", editVersion = 0,
                action = ApprovalAction.START, summary = "pending", requestedBy = "analyst"))
            submit(owner, "$members/$id", disable)
            assertEquals(ApprovalState.CANCELLED, requests.findById(waiting.id!!).get().state)
            requests.deleteById(waiting.id!!)
            submit(owner, "$members/$id", disable + ("enabled" to "true"), 409)
            assertEquals(403, status(member, "/admin/experiments/new"))
            login(member, "analyst")
            assertEquals(302, status(member, "/admin/experiments"))
            assertTrue(get(owner, page).contains("접근 중지"))
            submit(reviewer, members, add + mapOf("username" to "judge", "teamId" to review))
            login(member, "judge")
            assertEquals(200, status(member, "/admin/approvals"))
            assertEquals(403, status(member, "/admin/experiments/new"))
            assertEquals(403, status(member, page))
        } } }
    }

    @Test fun `production separates authors reviewers and stale decisions across the experiment lifecycle`() {
        val api = "/admin/experiments"
        HttpClient.newBuilder().cookieHandler(CookieManager()).build().use { writer ->
            HttpClient.newBuilder().cookieHandler(CookieManager()).build().use { reviewer ->
                for ((client, user) in listOf(writer to "writer", reviewer to "reviewer")) {
                    submit(client, "/login", mapOf("username" to user, "password" to "prism-test-password"))
                }
                features.register("checkout.price", "price", """{"mode":{"default":"simple"}}""")
                val exp = service.createExperiment(ExperimentCreateDto("review", "", "purchase",
                    listOf(VariantDto("A", 50), VariantDto("B", 50, """{"mode":"detail"}""")),
                    trafficAllocation = 30, featureKey = "checkout.price", guardrailEventNames = setOf("failure")))
                val id = exp.id!!
                val path = "$api/$id"
                fun current() = service.getExperimentById(id)
                fun version() = mapOf("editVersion" to current().editVersion.toString())
                fun pending() = requests.findByStateOrderByIdAsc(ApprovalState.PENDING).single()
                fun decide() = "/admin/approvals/${pending().id}/decision"
                val approve = mapOf("outcome" to "APPROVED")
                fun startForm() = version() + mapOf("reviewed" to "true", "launchVersion" to
                    Regex("""name="launchVersion"[^>]*value="([^"]+)"""").find(get(writer, "$path/preflight"))!!.groupValues[1])
                val start = startForm()
                assertTrue(get(writer, "$path/preflight").contains("시작 승인 요청"))
                for (status in listOf("ACTIVE", "PAUSED")) {
                    submit(writer, path, version() + mapOf("key" to exp.key, "status" to status, "goalEventName" to "purchase",
                        "variants[0].name" to "A", "variants[0].weight" to "50",
                        "variants[1].name" to "B", "variants[1].weight" to "50"), 400)
                }
                submit(writer, "$path/start", start)
                submit(writer, "$path/start", start, 400)
                assertEquals(ExperimentStatus.DRAFT, current().status)
                submit(writer, decide(), approve, 403)
                submit(reviewer, "$path/start", start, 403)
                submit(reviewer, decide(), mapOf("outcome" to "REJECTED"), 400)
                submit(reviewer, decide(), mapOf("outcome" to "REJECTED", "comment" to "검토 필요"))
                assertEquals(ExperimentStatus.DRAFT, current().status)
                submit(writer, "$path/start", start)
                assertTrue(get(reviewer, "/admin/approvals").contains("감시 규칙 0/1"))
                guardrails.configure(id, GuardrailRuleInput("failure", "A", 5, java.math.BigDecimal("1"), "oncall", true, -1))
                submit(reviewer, decide(), approve, 409)
                submit(writer, "/admin/approvals/${pending().id}/cancel", emptyMap())
                submit(writer, "$path/start", start, 409)
                submit(writer, "$path/start", startForm())
                val first = decide()
                submit(reviewer, first, approve)
                submit(reviewer, first, approve, 409)
                assertEquals(ExperimentStatus.ACTIVE, current().status)
                submit(writer, "$path/approval", version() + mapOf("action" to "INCREASE", "allocation" to "60"))
                submit(reviewer, decide(), approve)
                assertEquals(60, current().trafficAllocation)
                val automation = "$path/guardrails/automation"
                fun terms() = version() + mapOf("minutes" to "10", "steps" to "70, 90", "confirmed" to "true",
                    "fingerprint" to Regex("""name="fingerprint"[^>]*value="([a-f0-9]+)"""")
                        .find(get(writer, "$path/guardrails"))!!.groupValues[1])
                submit(reviewer, automation, terms(), 403)
                submit(writer, automation, terms())
                assertNull(current().automation)
                assertTrue(get(reviewer, "/admin/approvals").contains("60% → 70% → 90%"))
                guardrails.configure(id, GuardrailRuleInput("failure", "A", 6, java.math.BigDecimal("1"), "oncall", true, 0))
                submit(reviewer, decide(), approve, 409)
                submit(writer, "/admin/approvals/${pending().id}/cancel", emptyMap())
                submit(writer, automation, terms())
                submit(reviewer, decide(), approve)
                assertEquals("70,90", current().automation?.steps)
                submit(writer, "$path/approval", version() + mapOf("action" to "INCREASE", "allocation" to "80"), 400)
                submit(writer, "$automation/disable", version())
                assertNull(current().automation)
                submit(writer, "$path/approval", version() + mapOf("action" to "INCREASE", "allocation" to "80"))
                service.pauseExperiment(id)
                submit(reviewer, decide(), approve, 409)
                submit(writer, "/admin/approvals/${pending().id}/cancel", emptyMap())
                submit(writer, "$path/approval", version() + ("action" to "START"))
                submit(reviewer, decide(), approve)
                val now = LocalDateTime.now(ZoneOffset.UTC)
                for (v in listOf("A", "B")) repeat(20) { i ->
                    val user = "$v-$i"
                    val imp = impressions.save(ImpressionLogEntity(experimentKey = exp.key, userId = user, variant = v, timestamp = now))
                    if (i < (if (v == "A") 15 else 5)) conversions.save(ConversionLogEntity(experimentKey = exp.key, variant = v, userId = user,
                        impressionId = imp.id!!, eventName = "purchase", timestamp = now))
                }
                service.endExperiment(id, current().editVersion)
                val withoutReason = version() + mapOf("choice" to exp.variants.last().id.toString(), "releaseVersion" to "0")
                assertTrue(get(writer, path).contains("주 지표 악화"))
                submit(writer, "$path/release", withoutReason, 400)
                submit(writer, "$path/release", withoutReason + ("exceptionReason" to "   "), 400)
                val choose = withoutReason + ("exceptionReason" to "결제 단계 접근성 복구")
                submit(writer, "$path/release", choose)
                val summary = get(reviewer, "/admin/approvals")
                assertTrue(Regex("""<a [^>]*href="/admin/approvals"[^>]*aria-current="location"[^>]*>""").containsMatchIn(summary))
                assertTrue(summary.contains("<span>운영 승인</span>"))
                assertTrue(summary.contains("주 지표 악화") && summary.contains("차이 -50.00%p"))
                assertTrue(summary.contains("결제 단계 접근성 복구"))
                assertNull(features.definition("checkout.price").liveExperimentId)
                // A backfill confirmed after the author submitted must stop the reviewer too.
                val csv = OrderLedgerCsv.HEADER + "\n" +
                    "2c92b402-87ee-49e3-a571-1baa46bd5a1f,27fd5ecd-6324-42e4-aabe-81533ac0c04b,2025-01-01T00:00:00Z,500,USD,,"
                val batch = ledger.preview(id, csv.toByteArray(), "writer")
                ledger.request(id, batch, "writer")
                submit(reviewer, decide(), approve, 400)
                assertEquals(ApprovalAction.ADOPT, pending().action)
                assertNull(features.definition("checkout.price").liveExperimentId)
                jdbc.update("UPDATE ledger_entries SET state = 'EXPIRED', retry_at = NULL WHERE batch_id = ?", batch)
                impressions.save(ImpressionLogEntity(experimentKey = exp.key, userId = "late", variant = "B", timestamp = now))
                submit(reviewer, decide(), approve, 409)
                assertNull(features.definition("checkout.price").liveExperimentId)
                submit(writer, "/admin/approvals/${pending().id}/cancel", emptyMap())
                submit(writer, "$path/release", choose)
                submit(reviewer, decide(), approve)
                assertEquals(id, features.definition("checkout.price").liveExperimentId)
                val page = get(writer, "/admin/environments?experimentId=$id")
                val json = org.springframework.web.util.HtmlUtils.htmlUnescape(
                    Regex("""<textarea[^>]* readonly[^>]*>([\s\S]*?)</textarea>""").find(page)!!.groupValues[1])
                val transfer = mapOf("key" to "transferred", "blueprint" to json)
                submit(reviewer, "/admin/environments/import", transfer, 403)
                assertTrue(json.contains("\"shop\""))
                submit(writer, "/admin/environments/import", transfer + ("blueprint" to json.replace("\"shop\"", "\"other\"")), 400)
                submit(writer, "/admin/environments/import", transfer + ("blueprint" to json.replaceFirst("{", """{"status":"ACTIVE",""")), 400)
                submit(writer, "/admin/environments/import", transfer)
                val draft = experiments.findByKey("transferred")!!
                assertEquals(ExperimentStatus.DRAFT, draft.status)
                assertEquals(60, draft.trafficAllocation)
                assertEquals(exp.featureKey, draft.featureKey)
                assertNull(draft.startsAt)
                val next = service.createExperiment(ExperimentCreateDto("later", "", "purchase",
                    listOf(VariantDto("A", 50), VariantDto("B", 50)), startsAt = now.plusDays(1).withNano(0)))
                val later = "$api/${next.id}"
                val schedulePage = get(writer, "$later/preflight")
                assertTrue(schedulePage.contains("예약 승인 요청"))
                assertTrue(schedulePage.contains("""name="schedule" value="true""""))
                val schedule = mapOf("editVersion" to next.editVersion.toString(), "schedule" to "true", "reviewed" to "true",
                    "launchVersion" to Regex("""name="launchVersion"[^>]*value="([^"]+)"""").find(schedulePage)!!.groupValues[1])
                submit(writer, "$later/approval", schedule + ("action" to "SCHEDULE"), 400)
                submit(writer, "$later/start", schedule - "reviewed", 400)
                submit(writer, "$later/start", schedule + ("launchVersion" to "stale"), 409)
                submit(writer, "$later/start", schedule)
                assertEquals(ApprovalAction.SCHEDULE, pending().action)
                submit(reviewer, decide(), approve)
                assertEquals(ExperimentStatus.SCHEDULED, service.getExperimentById(next.id!!).status)
                assertTrue(requests.findAll().all { it.requestedBy == "writer" && (it.state == ApprovalState.CANCELLED || it.decidedBy == "reviewer") })
            }
        }
    }
}
