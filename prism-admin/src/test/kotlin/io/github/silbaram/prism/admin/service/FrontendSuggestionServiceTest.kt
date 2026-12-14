package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.VariantEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FrontendSuggestionServiceTest {
    private val ai = mockk<ExperimentAiClient> {
        every { status } returns ResultAiStatus(AiAvailability.READY)
    }
    private val suggestions = FrontendSuggestionService(ai)
    private val experiment = ExperimentEntity(key = "internal-experiment", description = "private description",
        goalEventName = "private-event", featureKey = "private.feature").apply {
        addVariant(VariantEntity(name = "private A", weight = 50, settingsJson = """{"count":0,"expanded":true}"""))
        addVariant(VariantEntity(name = "private B", weight = 50, settingsJson = """{"count":1,"expanded":false}"""))
    }

    @Test
    fun `only approved UI inputs go to the provider and equivalent configurations share their suggestion`() {
        experiment.addVariant(VariantEntity(name = "private C", weight = 0,
            settingsJson = """{"expanded":true,"count":0}"""))
        val payload = slot<String>()
        every { ai.complete(any(), capture(payload), any()) } returns """{"2":"접기","1":"펼치기"}"""
        assertEquals(listOf("펼치기", "접기", "펼치기"), suggestions.suggest(experiment, " 요약 ", " 의도 "))
        val mapper = jacksonObjectMapper()
        assertEquals(mapper.readTree("""{"screen":"요약","intent":"의도","configurations":{
            "1":{"expanded":true,"count":0},"2":{"expanded":false,"count":1}}}"""), mapper.readTree(payload.captured))
    }

    @Test
    fun `a code based experiment needs explicit intent and keeps all variants separate`() {
        experiment.featureKey = null
        experiment.variants.forEach { it.settingsJson = null }
        assertThrows(IllegalArgumentException::class.java) { suggestions.suggest(experiment, "요약", " ") }
        every { ai.complete(any(), any(), any()) } returns """{"1":"유지","2":"강조"}"""
        assertEquals(listOf("기존 화면과 동작을 유지합니다.", "강조"), suggestions.suggest(experiment, "버튼", "주문 유도"))
    }

    @Test
    fun `code based suggestions preserve the planned control without disclosing its name`() {
        experiment.featureKey = null
        val prompt = slot<String>()
        every { ai.complete(capture(prompt), any(), any()) } returns """{"1":"강조","2":"대조군 배경 교체"}"""
        assertEquals(listOf("강조", "기존 화면과 동작을 유지합니다."), suggestions.suggest(experiment, "요약", "주문 유도", "private B"))
        assertTrue(prompt.captured.contains("Keep screen 2 unchanged"))
        assertFalse(prompt.captured.contains("private B"))
    }

    @Test
    fun `malformed partial and unsafe responses are discarded as a whole`() {
        for (response in listOf(null, "{}", """{"1":"기존"}""", """{"1":"유지","1":"다른 제안","2":"강조"}""",
            """{"1":"유지","3":"강조"}""", """{"1":true,"2":"강조"}""", """{"1":"유지","2":" "}""",
            """{"1":"유지","2":"https://example.com"}""", """{"1":"유지","2":"a\u202eb"}""",
            """{"1":"유지","2":"\ud800"}""", """{"1":"유지","2":"<script>"}""", """{"1":"유지","2":"강조"} {}""",
            """{"1":"유지","2":"${"a".repeat(241)}"}""")) {
            every { ai.complete(any(), any(), any()) } returns response
            assertNull(suggestions.suggest(experiment, "요약", ""), response)
        }
    }

    @Test
    fun `invalid inputs unavailable provider and oversized payloads never incur a model call`() {
        for ((screen, intent) in listOf(" " to "", "x".repeat(201) to "", "주문" to "x".repeat(256))) {
            assertThrows(IllegalArgumentException::class.java) { suggestions.suggest(experiment, screen, intent) }
        }
        every { ai.status } returns ResultAiStatus(AiAvailability.LOCAL_ONLY)
        assertNull(suggestions.suggest(experiment, "요약", ""))
        every { ai.status } returns ResultAiStatus(AiAvailability.READY)
        experiment.variants.first().settingsJson = "x".repeat(16_384)
        assertNull(suggestions.suggest(experiment, "요약", ""))
        verify(exactly = 0) { ai.complete(any(), any(), any()) }
    }
}
