package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

class ExperimentDesignDraftServiceTest {
    @Test
    fun `configuration error keeps catalog candidates available`() {
        val catalog = mockk<EventCatalogService>()
        every { catalog.catalog("") } returns EventCatalog(listOf(CatalogEvent("purchase", "", true, 1, 1, null)), false)
        val ai = ExperimentAiClient(ResultAiProperties(provider = "typo"))
        val draft = ExperimentDesignDraftService(catalog, ai, mockk()).preview("idea", "")
        assertEquals(ExplanationSource.CONFIGURATION_ERROR, draft.source)
        assertEquals("purchase", draft.candidates.single().name)
    }

    @Test
    fun `AI can select known catalog events and unknown candidates fall back to manual review`() {
        val catalog = mockk<EventCatalogService>()
        every { catalog.catalog("checkout") } returns EventCatalog(listOf(
            CatalogEvent("checkout_completed", "internal catalog description", true, 7, 1, null),
            CatalogEvent("checkout_failed", "", false, 0, 0, null)
        ), false)
        val mapper = jacksonObjectMapper()
        val request = AtomicReference("")
        val selection = AtomicReference("""{"hypothesis":"결제 단계를 줄이면 구매 완료율이 올라간다.","goalEventId":1,"guardrailEventIds":[2]}""")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            exchange.use {
                request.set(exchange.requestBody.bufferedReader().readText())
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
            val features = mockk<FeatureDefinitionService>()
            every { features.fields("checkout.summary") } returns mapOf(
                "layout" to io.github.silbaram.prism.core.model.FeatureField("standard", listOf("standard", "compact")))
            val drafts = ExperimentDesignDraftService(catalog, ai, features)
            val idea = "결제 단계 축소"
            val draft = drafts.preview(idea, "checkout")
            assertEquals(ExplanationSource.AI_ASSISTED, draft.source)
            assertEquals("checkout_completed", draft.goal?.name)
            assertTrue(draft.goal!!.collected)
            assertEquals(listOf(DesignEvent("checkout_failed", false, false)), draft.guardrails)
            val payload = mapper.readTree(request.get())
            assertEquals(600, payload.path("max_completion_tokens").asInt())
            assertFalse(request.get().contains("internal catalog description"))
            assertFalse(request.get().contains("test-key"))

            selection.set("""{"hypothesis":"결제 완료율을 높인다.","goalEventId":1,"guardrailEventIds":[],"variantSettings":{"layout":"compact"}}""")
            assertEquals(DesignVariantSettings("checkout.summary", mapOf("layout" to "compact")),
                drafts.preview(idea, "checkout", "checkout.summary").variantSettings)
            selection.set("""{"hypothesis":"결제 완료율을 높인다.","goalEventId":1,"guardrailEventIds":[],"variantSettings":{"layout":"unsupported"}}""")
            val invalidSettings = drafts.preview(idea, "checkout", "checkout.summary")
            assertEquals(ExplanationSource.MODEL_UNAVAILABLE, invalidSettings.source)
            assertNull(invalidSettings.variantSettings)

            selection.set("""{"hypothesis":"결제 완료율을 높인다.","goalEventId":99,"guardrailEventIds":[2]}""")
            val invalid = drafts.preview(idea, "checkout")
            assertEquals(ExplanationSource.MODEL_UNAVAILABLE, invalid.source)
            assertEquals(idea, invalid.hypothesis)
            assertNull(invalid.goal)
            assertTrue(invalid.guardrails.isEmpty())
            assertEquals(draft.candidates, invalid.candidates)
        } finally {
            ai.close()
            server.stop(0)
        }
    }
}
