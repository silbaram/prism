package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.MetricDirection
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PrimaryMetric
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import org.mockito.Mockito

class FollowUpServiceTest {
    private val base = ReleaseArm("sensitive-A", 40, 25.0, 0.0, 0.0, emptyList())
    private val test = ReleaseArm("sensitive-B", 40, 50.0, 25.0, 100.0, emptyList())
    private val review = ReleaseReview(PrimaryMetric.CONVERSION_RATE, base.variant, false, listOf(base, test),
        SrmStatus.PASS, 0, emptyList(), emptyList(), null, false)

    @Test fun `does not call a provider on insufficient, invalid or unsafe evidence`() {
        for (invalid in listOf(review.copy(issues = listOf("관측 대기")), review.copy(manualOnly = true),
                review.copy(rows = listOf(base, test.copy(blocked = listOf("실패율 악화")))))) {
            val result = proposeFollowUp(FollowUpBasis(invalid, test, null)) { error("unexpected request") }
            assertNull(result.hypothesis)
            assertTrue(result.observations.isNotEmpty())
        }
    }

    @Test fun `only shared page steps with adequate samples and unambiguous exits suggest simplification`() {
        fun edge(kind: SessionFlowKind, reached: Int): FlowComparison {
            val page = SessionFlowNode(1, SessionFlowKind.PAGE, listOf("/private"), null, 20, 20, emptyList())
            val edge = SessionFlowEdge(page, page.copy(id = 2, kind = kind), 8)
            return FlowComparison(edge, listOf(TransitionRate(base.variant, 1, 10, emptyList()),
                TransitionRate(test.variant, 7, reached, emptyList())), base.variant)
        }
        fun signal(kind: SessionFlowKind, n: Int) = exitSignal(listOf(edge(kind, n)), base.variant, test.variant)
        assertNull(signal(SessionFlowKind.EXIT_CANDIDATES, 10))
        assertNull(signal(SessionFlowKind.ENDED, 9))
        assertNull(signal(SessionFlowKind.OBSERVING, 10))
        val exit = checkNotNull(signal(SessionFlowKind.ENDED, 10))
        val response = proposeFollowUp(FollowUpBasis(review, test, exit)) { payload ->
            assertFalse("sensitive" in payload || "private" in payload)
            assertTrue("60.0" in payload && "25.0" in payload)
            """{"strategy":"SIMPLIFY"}"""
        }
        assertTrue(response.assisted)
        assertTrue(response.observations.any { "/private" in it && "7/10" in it })
        assertTrue("입력" in response.hypothesis!!)
    }

    @Test fun `OpenAI compatible client requests a JSON choice and never sends local labels`() {
        val mapper = jacksonObjectMapper()
        val sent = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { request ->
            request.use {
                sent.set(it.requestBody.bufferedReader().readText())
                val bytes = mapper.writeValueAsBytes(mapOf("choices" to listOf(mapOf("finish_reason" to "stop",
                    "message" to mapOf("content" to """{"strategy":"CLARIFY"}""")))))
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        val client = ExperimentAiClient(ResultAiProperties(openai = ResultAiProperties.Connection("test-key", "test-model",
            "http://127.0.0.1:${server.address.port}/chat/completions")))
        try {
            val reader = Mockito.mock(FollowUpEvidenceReader::class.java)
            Mockito.`when`(reader.read(7L)).thenReturn(FollowUpBasis(review, test, null))
            val proposal = FollowUpService(reader, client).suggest(7L)
            assertTrue(proposal.assisted)
            assertTrue("안내 문구" in proposal.hypothesis!!)
            assertFalse("sensitive" in sent.get())
            assertTrue("JSON" in mapper.readTree(sent.get()).path("messages").first().path("content").asText())
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test fun `isolate only changed fields without disclosing names or values to AI`() {
        val fields = changedSettings("""{"layout":"private","copyText":"hidden","enabled":true}""",
            """{"enabled":true,"copyText":"secret","layout":"wide"}""")
        assertEquals(listOf("copyText", "layout"), fields)
        val revenue = review.copy(metric = PrimaryMetric.NET_REVENUE_PER_USER, planned = true, revenueCurrency = "KWD")
        val basis = FollowUpBasis(revenue, test, null, fields)
        val result = proposeFollowUp(basis) { payload ->
            assertFalse(listOf("layout", "copyText", "private", "hidden", "secret", "wide").any { it in payload })
            assertEquals(2, jacksonObjectMapper().readTree(payload).path("changedFieldCount").intValue())
            """{"strategy":"ISOLATE"}"""
        }
        assertTrue(result.assisted)
        assertTrue(result.observations.any { "25.000KWD" in it })
        assertTrue("copyText" in result.hypothesis!! && "순매출" in result.hypothesis)
        assertEquals(result.copy(assisted = false), proposeFollowUp(basis) { null })
        val single = proposeFollowUp(basis.copy(changedFields = listOf("layout"))) { """{"strategy":"ISOLATE"}""" }
        assertFalse(single.assisted)
        assertFalse("copyText" in single.hypothesis!!)
    }

    @Test fun `a decrease goal guides proposed changes while replication preserves the observed sign`() {
        val basis = FollowUpBasis(review.copy(direction = MetricDirection.DECREASE, planned = true), test, null)
        val change = proposeFollowUp(basis) { payload ->
            assertEquals("DECREASE", jacksonObjectMapper().readTree(payload).path("direction").asText())
            """{"strategy":"CLARIFY"}"""
        }
        assertTrue("감소할 것이다" in change.hypothesis!!)
        assertTrue("높을 것이다" in proposeFollowUp(basis) { null }.hypothesis!!)
    }

    @Test fun `unsupported output and absent provider both fall back to a bounded local draft`() {
        val basis = FollowUpBasis(review, test, null)
        val local = proposeFollowUp(basis) { null }
        assertFalse(local.assisted)
        assertTrue(local.hypothesis!!.length in 1..255)
        assertEquals(local, proposeFollowUp(basis) { """{"strategy":"SIMPLIFY"}""" })
        assertEquals(local, proposeFollowUp(basis) { "REPLICATE <script>" })
        assertEquals(local, proposeFollowUp(basis) { """{"strategy":"CLARIFY","text":123}""" })
        assertEquals(local, proposeFollowUp(basis) { """{"strategy":"CLARIFY","strategy":"CLARIFY"}""" })
        assertTrue(proposeFollowUp(basis) { """{"strategy":"CLARIFY"}""" }.assisted)
    }
}
