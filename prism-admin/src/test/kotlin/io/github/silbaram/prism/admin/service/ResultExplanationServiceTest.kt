package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ResultExplanationServiceTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ResultAiProperties::class)
    class AiConfiguration

    @Test
    fun `Admin reads the default OpenAI connection from provider-specific environment settings`() {
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(AiConfiguration::class.java)
            .withPropertyValues(
                "PRISM_RESULTS_AI_MIN_GROUP_USERS=17",
                "PRISM_RESULTS_AI_OPENAI_API_KEY=test-token",
                "PRISM_RESULTS_AI_OPENAI_MODEL=test-model",
                "PRISM_RESULTS_AI_OPENAI_ENDPOINT=http://localhost/v1/chat/completions"
            ).run { context ->
                val ai = context.getBean(ResultAiProperties::class.java)
                assertEquals("openai", ai.provider)
                assertEquals(17, ai.minGroupUsers)
                assertEquals("test-token", ai.openai.apiKey)
                assertEquals("test-model", ai.openai.model)
                assertEquals("http://localhost/v1/chat/completions", ai.openai.endpoint)
            }
    }

    private val stats = ExperimentStats("private-experiment-name", "private-event-name", listOf(
        VariantStats("private-control-name", 100, 10, 10.0, ConfidenceInterval(5.0, 17.0)),
        VariantStats("private-treatment-name", 100, 20, 20.0, ConfidenceInterval(13.0, 29.0))
    ), SrmResult(SrmStatus.PASS, "배정 검사 통과"), GroupComparison(ComparisonStatus.AVAILABLE, "전체 검정 결과", 3.9, 0.048, 1))

    private fun evidence(data: ExperimentStats = stats, progress: SampleProgress? = null, guards: Boolean = false) =
        ResultEvidence(data, progress, guards, QualityReport(java.time.LocalDateTime.now(), 15, 300, emptyList(),
            data.srm, null, PipelineObservationState.NOT_CONFIGURED, null, false),
            pending = progress?.rows?.sumOf { it.pending } ?: 0)

    @Test
    fun `local explanation uses the sample plan and preserves blocked states`() {
        val ai = ExperimentAiClient(ResultAiProperties())
        try {
            val service = ResultExplanationService(ResultExplanationModel(ai))
            val pending = GroupComparison(ComparisonStatus.INSUFFICIENT_DATA, "전환 관측과 수집 대기 중입니다.")
            val design = SampleDesign("private-hypothesis", 10.0, 5.0, 80, 300, 1, mapOf("private-control-name" to 80), 1, 48)
            val progress = SampleProgress(design, listOf(SampleProgressRow("private-control-name", 80, 80, 20)),
                minimumDaysReached = true, firstExposure = null, comparison = pending)
            val report = service.explain(evidence(stats, progress, true))
            assertEquals(ExplanationSource.LOCAL, report.source)
            assertTrue(report.planned)
            assertEquals("관측 조건 미충족", report.decision)
            assertTrue(report.reason.contains("20명"))
            assertEquals(20.0, report.observations.last().value)
            assertTrue(report.checks.contains(ExplanationCheck.SAMPLE_WINDOW.description))
            assertEquals("판단 보류", service.explain(evidence(stats.copy(srm = SrmResult(SrmStatus.MISMATCH, "배정 비율 이상")),
                progress, false)).decision)
        } finally {
            ai.close()
        }
    }

    @Test
    fun `omnibus result never names a winner and sample shortage precedes a positive result`() {
        val ai = ExperimentAiClient(ResultAiProperties())
        try {
            val service = ResultExplanationService(ResultExplanationModel(ai))
            assertTrue("개별 승자를 정할 수 없습니다" in service.explain(evidence()).reason)
            val alert = service.explain(evidence(guards = true).copy(guardrailAlert = true))
            assertEquals("판단 보류", alert.decision)
            assertEquals(ExplanationCheck.GUARDRAILS.description, alert.checks.first())
            assertNull(alert.pValue)
            val boundary = stats.copy(comparison = stats.comparison.copy(pValue = 0.05))
            assertTrue("근거가 부족" in service.explain(evidence(boundary)).reason)
            val design = SampleDesign("private-hypothesis", 10.0, 5.0, 80, 300, 1, mapOf("A" to 120), 1, 48)
            val progress = SampleProgress(design, listOf(SampleProgressRow("A", 100, 120, 5)),
                minimumDaysReached = false, firstExposure = null, comparison = stats.comparison)
            val short = service.explain(evidence(progress = progress))
            assertEquals("표본 부족", short.decision)
            assertTrue("20명 부족" in short.reason)
            val running = stats.copy(stats = stats.stats.map { it.copy(conversions = 1, cvr = 1.0) },
                comparison = GroupComparison(ComparisonStatus.NOT_ENDED, "진행 중"))
            val sparse = service.explain(evidence(running))
            assertEquals("표본 부족", sparse.decision)
            assertTrue("기대 전환" in sparse.reason)
            assertNull(sparse.pValue)
            assertEquals(2, short.warnings.size)
            assertNull(short.pValue)
        } finally {
            ai.close()
        }
    }

    @Test
    fun `model receives anonymous aggregates and cannot override facts or judgement`() {
        val mapper = jacksonObjectMapper()
        val sent = AtomicReference("")
        val calls = AtomicInteger()
        val selection = AtomicReference("""{"groups":[2,1],"checks":["COLLECTION","ANALYSIS_PLAN"]}""")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            exchange.use {
                calls.incrementAndGet()
                sent.set(exchange.requestBody.bufferedReader().readText())
                val response = mapper.writeValueAsBytes(mapOf("choices" to listOf(mapOf("finish_reason" to "stop",
                    "message" to mapOf("content" to selection.get())))))
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.write(response)
            }
        }
        server.start()
        val ai = ExperimentAiClient(ResultAiProperties(openai = ResultAiProperties.Connection("test-key", "test-model",
            "http://127.0.0.1:${server.address.port}/chat/completions")))
        try {
            val service = ResultExplanationService(ResultExplanationModel(ai))
            val report = service.explain(evidence())
            assertEquals(ExplanationSource.AI_ASSISTED, report.source)
            assertEquals("검정 결과 확인 가능", report.decision)
            assertEquals("private-treatment-name", report.observations.first().variant)
            assertEquals(20.0, report.observations.first().value)
            assertEquals(ExplanationCheck.COMPARISON.description, report.checks.first())
            assertFalse(sent.get().contains("private-"))
            assertFalse(sent.get().contains("test-key"))
            val payload = mapper.readTree(sent.get())
            assertFalse(payload.path("store").asBoolean(true))
            val facts = mapper.readTree(payload.path("messages").path(1).path("content").asText())
            assertEquals(100, facts.path("groups").path(0).path("users").asInt())
            assertEquals(0.048, facts.path("pValue").asDouble())
            service.explain(evidence())
            assertEquals(1, calls.get())

            selection.set("""{"groups":[2],"checks":["DECLARE_WINNER"],"decision":"Variant won"}""")
            val unsafe = stats.copy(srm = SrmResult(SrmStatus.MISMATCH, "배정 비율 이상"),
                comparison = GroupComparison(ComparisonStatus.BLOCKED, "추론 차단"))
            val fallback = service.explain(evidence(unsafe))
            assertEquals(ExplanationSource.MODEL_UNAVAILABLE, fallback.source)
            assertEquals("판단 보류", fallback.decision)
            assertEquals(ExplanationCheck.ALLOCATION.description, fallback.checks.first())
            assertEquals(2, calls.get())

            val plan = AnalysisPlanEntity(77777777L, "private-control-name", 24, 0,
                primaryMetric = PrimaryMetric.CUSTOM, revenueCurrency = "USD",
                customMetric = CustomMetric("private-metric", MetricNumerator.NET_REVENUE, MetricDenominator.VALID_ORDERS))
            val metric = AdvancedReport(plan, available = true, metricResults = listOf(
                MetricResult("private-control-name", 100, 1.0, null, null),
                MetricResult("private-treatment-name", 100, 4.0, 3.0, AnalysisInterval(2.0, 4.0))))
            val delayed = evidence().copy(plan = plan, metric = metric, ended = true, ledgerPending = 3,
                quality = evidence().quality.copy(pipelineIssue = "private-pipeline"))
            for (invalid in listOf(
                """{"groups":[2],"checks":["DECLARE_WINNER"]}""",
                """{"groups":[2],"checks":["COMPARISON"]}""",
                """{"groups":[2],"groups":[1],"checks":["LEDGER"]}""",
                """{"groups":[2],"checks":["LEDGER"]} {}"""
            )) {
                selection.set(invalid)
                assertEquals(ExplanationSource.MODEL_UNAVAILABLE, service.explain(delayed).source)
            }
            selection.set("""{"groups":[2],"checks":["ANALYSIS_PLAN"]}""")
            val held = service.explain(delayed)
            assertEquals(ExplanationSource.AI_ASSISTED, held.source)
            assertEquals("판단 보류", held.decision)
            assertEquals("private-pipeline", held.reason)
            assertTrue(held.warnings.any { "3건" in it })
            assertEquals(2, held.observations.size)
            assertTrue(held.observations.all { it.interval == null && it.difference == null })
            assertEquals(ExplanationCheck.COLLECTION.description, held.checks.first())
            assertFalse("private-" in sent.get() || "77777777" in sent.get())
            val input = mapper.readTree(mapper.readTree(sent.get()).path("messages").path(1).path("content").asText())
            assertEquals("CUSTOM", input.path("metric").asText())
            assertEquals("BLOCKED", input.path("comparison").asText())
            assertTrue(input.path("pValue").isNull)
            assertTrue(input.path("groups").all { it.path("difference").isNull && it.path("converted").isNull })
            assertTrue(input.path("groups").all { it.path("value").isNull })
            assertEquals(4.0, held.observations.first().value)
        } finally {
            ai.close()
            server.stop(0)
        }
    }

    @Test
    fun `small or insufficient groups never reach the provider and revenue stays local at the threshold`() {
        assertThrows(IllegalArgumentException::class.java) { ResultAiProperties(minGroupUsers = 1) }
        val sent = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            exchange.use {
                sent.add(exchange.requestBody.bufferedReader().readText())
                val response = """{"choices":[{"finish_reason":"stop","message":{"content":"{\"groups\":[1],\"checks\":[\"ANALYSIS_PLAN\"]}"}}]}""".toByteArray()
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.write(response)
            }
        }
        server.start()
        val ai = ExperimentAiClient(ResultAiProperties(minGroupUsers = 12, openai = ResultAiProperties.Connection(
            "test-key", "test-model", "http://127.0.0.1:${server.address.port}/chat/completions")))
        try {
            val service = ResultExplanationService(ResultExplanationModel(ai))
            val plan = AnalysisPlanEntity(1, "A", 168, 1, primaryMetric = PrimaryMetric.NET_REVENUE_PER_USER, revenueCurrency = "USD")
            fun revenue(users: Long) = evidence().copy(plan = plan, control = "A", ended = true,
                metric = AdvancedReport(plan, available = true, metricResults = listOf(
                    MetricResult("A", 100, 0.0, null, null),
                    MetricResult("B", users, 314.15, 314.15, AnalysisInterval(310.0, 320.0)))))
            for (users in listOf(0L, 1L, 11L)) {
                val local = service.explain(revenue(users))
                assertEquals(ExplanationSource.LOCAL, local.source)
                assertTrue(local.localSampleOnly)
            }
            val sparse = stats.copy(comparison = GroupComparison(ComparisonStatus.INSUFFICIENT_DATA, "전환 표본 부족"))
            assertTrue(service.explain(evidence(sparse)).localSampleOnly)
            assertTrue(sent.isEmpty())
            val assisted = service.explain(revenue(12))
            assertEquals(ExplanationSource.AI_ASSISTED, assisted.source)
            assertEquals(314.15, assisted.observations.last().difference)
            val mapper = jacksonObjectMapper()
            val input = mapper.readTree(mapper.readTree(sent.single()).path("messages").path(1).path("content").asText())
            val groups = input.path("groups")
            assertEquals(2, groups.size())
            assertTrue(groups.first().path("control").asBoolean())
            assertTrue(groups.all { row -> listOf("value", "difference", "lower", "upper").all { row.path(it).isNull } })
        } finally {
            ai.close()
            server.stop(0)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["anthropic", "gemini"])
    fun `native providers use their API and never forward a redirect`(provider: String) {
        val mapper = jacksonObjectMapper()
        val anthropic = provider == "anthropic"
        val path = if (anthropic) "/v1/messages" else "/v1beta/models/test-model:generateContent"
        val keyHeader = if (anthropic) "x-api-key" else "x-goog-api-key"
        val requests = ConcurrentLinkedQueue<String>()
        val body = AtomicReference("")
        val key = AtomicReference<String?>()
        val redirect = AtomicBoolean()
        val content = """{"groups":[2,1],"checks":["COLLECTION","ANALYSIS_PLAN"]}"""
        val response = if (anthropic) mapOf("id" to "msg_test", "type" to "message", "model" to "test-model",
            "role" to "assistant", "stop_reason" to "end_turn", "stop_sequence" to null,
            "content" to listOf(mapOf("type" to "text", "text" to content)),
            "usage" to mapOf("input_tokens" to 50, "output_tokens" to 20))
        else mapOf("modelVersion" to "test-model", "candidates" to listOf(mapOf("finishReason" to "STOP", "index" to 0,
            "content" to mapOf("role" to "model", "parts" to listOf(mapOf("text" to "internal reasoning", "thought" to true),
                mapOf("text" to content.take(10)), mapOf("text" to content.drop(10)))))),
            "usageMetadata" to mapOf("promptTokenCount" to 50, "candidatesTokenCount" to 20, "totalTokenCount" to 70))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                requests.add(exchange.requestURI.path)
                key.set(exchange.requestHeaders.getFirst(keyHeader))
                body.set(exchange.requestBody.bufferedReader().readText())
                if (redirect.get()) {
                    exchange.responseHeaders.add("Location", "/unexpected-destination")
                    exchange.sendResponseHeaders(302, -1)
                } else {
                    val json = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, json.size.toLong())
                    exchange.responseBody.write(json)
                }
            }
        }
        server.start()
        val active = ResultAiProperties.Connection("test-key", "test-model", "http://127.0.0.1:${server.address.port}")
        val inactive = ResultAiProperties.Connection("other-provider-key", "other-provider-model", "http://127.0.0.1:1")
        val ai = ExperimentAiClient(ResultAiProperties(provider = provider, openai = inactive,
            anthropic = if (anthropic) active else inactive,
            gemini = if (anthropic) inactive else active))
        try {
            val service = ResultExplanationService(ResultExplanationModel(ai))
            val report = service.explain(evidence())
            assertEquals(ExplanationSource.AI_ASSISTED, report.source)
            assertEquals(if (anthropic) "Anthropic" else "Google Gemini", report.provider)
            assertEquals("private-treatment-name", report.observations.first().variant)
            assertEquals("test-key", key.get())
            assertFalse(body.get().contains("private-"))
            assertFalse(body.get().contains("test-key"))
            val payload = mapper.readTree(body.get())
            val outputLimit = if (anthropic) payload.path("max_tokens") else payload.path("generationConfig").path("maxOutputTokens")
            assertEquals(200, outputLimit.asInt())
            assertEquals(listOf(path), requests.toList())

            redirect.set(true)
            val blocked = stats.copy(comparison = GroupComparison(ComparisonStatus.BLOCKED, "검정 보류"))
            val fallback = service.explain(evidence(blocked))
            assertEquals(ExplanationSource.MODEL_UNAVAILABLE, fallback.source)
            assertEquals("판단 보류", fallback.decision)
            assertEquals(listOf(path, path), requests.toList())
        } finally {
            ai.close()
            server.stop(0)
        }
    }

    @Test
    fun `invalid provider or endpoint is reported consistently before a model call`() {
        for (properties in listOf(ResultAiProperties(provider = "typo"), ResultAiProperties(openai = ResultAiProperties.Connection(apiKey = "key", endpoint = "/relative")))) {
            val ai = ExperimentAiClient(properties)
            assertEquals(AiAvailability.INVALID, ai.status.availability)
            assertNull(ai.status.providerLabel)
            val report = ResultExplanationService(ResultExplanationModel(ai)).explain(evidence())
            assertEquals(ExplanationSource.CONFIGURATION_ERROR, report.source)
        }
    }

    @Test
    fun `changing the provider does not reuse a key configured for a different API`() {
        val ai = ExperimentAiClient(ResultAiProperties(provider = "gemini", openai = ResultAiProperties.Connection(apiKey = "openai-key"),
            anthropic = ResultAiProperties.Connection(apiKey = "anthropic-key")))
        assertFalse(ai.status.ready)
        assertEquals(ExplanationSource.LOCAL, ResultExplanationService(ResultExplanationModel(ai)).explain(evidence()).source)
    }
}
