package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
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
                "PRISM_RESULTS_AI_OPENAI_API_KEY=test-token",
                "PRISM_RESULTS_AI_OPENAI_MODEL=test-model",
                "PRISM_RESULTS_AI_OPENAI_ENDPOINT=http://localhost/v1/chat/completions"
            ).run { context ->
                val ai = context.getBean(ResultAiProperties::class.java)
                assertEquals("openai", ai.provider)
                assertEquals("test-token", ai.openai.apiKey)
                assertEquals("test-model", ai.openai.model)
                assertEquals("http://localhost/v1/chat/completions", ai.openai.endpoint)
            }
    }

    private val stats = ExperimentStats("private-experiment-name", "private-event-name", listOf(
        VariantStats("private-control-name", 100, 10, 10.0, ConfidenceInterval(5.0, 17.0)),
        VariantStats("private-treatment-name", 100, 20, 20.0, ConfidenceInterval(13.0, 29.0))
    ), SrmResult(SrmStatus.PASS, "배정 검사 통과"), GroupComparison(ComparisonStatus.AVAILABLE, "전체 검정 결과"))

    @Test
    fun `local explanation uses the sample plan and preserves blocked states`() {
        val ai = ExperimentAiClient(ResultAiProperties())
        try {
            val service = ResultExplanationService(ResultExplanationModel(ai))
            val pending = GroupComparison(ComparisonStatus.INSUFFICIENT_DATA, "전환 관측과 수집 대기 중입니다.")
            val design = SampleDesign("private-hypothesis", 10.0, 5.0, 80, 300, 1, mapOf("private-control-name" to 80), 1, 48)
            val progress = SampleProgress(design, listOf(SampleProgressRow("private-control-name", 80, 80, 20)),
                minimumDaysReached = true, firstExposure = null, comparison = pending)
            val report = service.explain(stats, progress, true)
            assertEquals(ExplanationSource.LOCAL, report.source)
            assertTrue(report.usesSamplePlan)
            assertEquals("관측 조건 미충족", report.decision)
            assertEquals(pending.message, report.reason)
            assertEquals(20.0, report.observations.last().cvr)
            assertTrue(report.checks.contains(ExplanationCheck.SAMPLE_WINDOW.description))
            assertEquals("판단 보류", service.explain(stats.copy(srm = SrmResult(SrmStatus.MISMATCH, "배정 비율 이상")),
                progress, false).decision)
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
            val report = service.explain(stats, null, false)
            assertEquals(ExplanationSource.AI_ASSISTED, report.source)
            assertEquals("검정 결과 확인 가능", report.decision)
            assertEquals("private-treatment-name", report.observations.first().variant)
            assertEquals(20.0, report.observations.first().cvr)
            assertEquals(ExplanationCheck.COMPARISON.description, report.checks.first())
            assertFalse(sent.get().contains("private-"))
            assertFalse(sent.get().contains("test-key"))
            val payload = mapper.readTree(sent.get())
            assertFalse(payload.path("store").asBoolean(true))
            val facts = mapper.readTree(payload.path("messages").path(1).path("content").asText())
            assertEquals(100, facts.path("groups").path(0).path("exposed").asInt())
            service.explain(stats, null, false)
            assertEquals(1, calls.get())

            selection.set("""{"groups":[2],"checks":["DECLARE_WINNER"],"decision":"Variant won"}""")
            val unsafe = stats.copy(srm = SrmResult(SrmStatus.MISMATCH, "배정 비율 이상"),
                comparison = GroupComparison(ComparisonStatus.BLOCKED, "추론 차단"))
            val fallback = service.explain(unsafe, null, false)
            assertEquals(ExplanationSource.MODEL_UNAVAILABLE, fallback.source)
            assertEquals("판단 보류", fallback.decision)
            assertEquals(ExplanationCheck.ALLOCATION.description, fallback.checks.first())
            assertEquals(2, calls.get())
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
            val report = service.explain(stats, null, false)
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
            val fallback = service.explain(blocked, null, false)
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
            val report = ResultExplanationService(ResultExplanationModel(ai)).explain(stats, null, false)
            assertEquals(ExplanationSource.CONFIGURATION_ERROR, report.source)
        }
    }

    @Test
    fun `changing the provider does not reuse a key configured for a different API`() {
        val ai = ExperimentAiClient(ResultAiProperties(provider = "gemini", openai = ResultAiProperties.Connection(apiKey = "openai-key"),
            anthropic = ResultAiProperties.Connection(apiKey = "anthropic-key")))
        assertFalse(ai.status.ready)
        assertEquals(ExplanationSource.LOCAL, ResultExplanationService(ResultExplanationModel(ai)).explain(stats, null, false).source)
    }
}
