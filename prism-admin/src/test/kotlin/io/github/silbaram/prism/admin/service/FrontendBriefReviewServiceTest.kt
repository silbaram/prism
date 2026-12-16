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

class FrontendBriefReviewServiceTest {
    private val ai = mockk<ExperimentAiClient> {
        every { status } returns ResultAiStatus(AiAvailability.READY)
    }
    private val reviews = FrontendBriefReviewService(ai)
    private val experiment = ExperimentEntity(key = "internal", description = "private hypothesis",
        goalEventName = "private-event", featureKey = "private.feature").apply {
        addVariant(VariantEntity(name = "private A", weight = 50, settingsJson = """{"count":0,"expanded":true}"""))
        addVariant(VariantEntity(name = "private B", weight = 50, settingsJson = """{"count":1,"expanded":false}"""))
    }
    private val displays = """[" 기존, 펼침 ","펼침"]"""
    private val item = """{"category":"SETTINGS","field":"2","reason":"기본 상태가 다릅니다.","suggestion":"처음에는 접어 두세요."}"""
    private val mapper = jacksonObjectMapper()

    @Test
    fun `review uses only numbered saved values and the current text and returns bounded findings`() {
        val payload = slot<String>()
        every { ai.complete(any(), capture(payload), any()) } returns """{"findings":[$item]}"""
        val result = reviews.review(experiment, " 요약 ", " 강조 ", displays)
        assertEquals(listOf(BriefFinding("SETTINGS", "2", "기본 상태가 다릅니다.", "처음에는 접어 두세요.")), result)
        assertEquals(mapper.readTree("""{"screen":"요약","intent":"강조","variants":{
            "1":{"values":{"count":0,"expanded":true},"display":"기존, 펼침"},
            "2":{"values":{"count":1,"expanded":false},"display":"펼침"}}}"""), mapper.readTree(payload.captured))
    }

    @Test
    fun `code based review omits settings and accepts incomplete descriptions and empty feedback`() {
        experiment.featureKey = null
        val payload = slot<String>()
        every { ai.complete(any(), capture(payload), any()) } returns """{"findings":[]}"""
        assertEquals(emptyList<BriefFinding>(), reviews.review(experiment, "요약", "", """["","한 줄"]"""))
        assertEquals(mapper.readTree("""{"screen":"요약","intent":"","variants":{
            "1":{"values":{},"display":""},"2":{"values":{},"display":"한 줄"}}}"""), mapper.readTree(payload.captured))
        every { ai.complete(any(), any(), any()) } returns """{"findings":[$item]}"""
        assertNull(reviews.review(experiment, "요약", "", displays))
        every { ai.complete(any(), any(), any()) } returns """{"findings":[$item]}""".replace("SETTINGS", "ALIGNMENT")
        assertNull(reviews.review(experiment, "요약", "", displays))
        assertEquals("ALIGNMENT", reviews.review(experiment, "요약", "빠르게", displays)?.single()?.category)
    }

    @Test
    fun `discard whole malformed misleading or unsafe replies`() {
        val badItems = listOf("null", "true", item.replace("SETTINGS", "LOW_RISK"), item.replace("\"2\"", "2"),
            item.replace("\"2\"", "\"3\""), item.replace("\"2\"", "\"intent\""), item.replace("reason", "note"),
            item.replace("기본 상태가 다릅니다.", " "), item.replace("기본 상태가 다릅니다.", "<img>"),
            item.replace("기본 상태가 다릅니다.", "https://example.com"), item.replace("기본 상태가 다릅니다.", "x".repeat(161)),
            item.replace("기본 상태가 다릅니다.", "a\\nb"), item.replace("기본 상태가 다릅니다.", "a\\u202eb"))
        val valid = item.replace("SETTINGS", "CLARITY").replace("\"2\"", "\"screen\"")
        val six = listOf("CLARITY", "DISTINCTION", "SETTINGS").flatMap { category ->
            listOf("1", "2").map { item.replace("SETTINGS", category).replace("\"2\"", "\"$it\"") }
        }
        val responses = listOf(null, "{}", """{"findings":true}""", """{"findings":[],"other":true}""",
            """{"findings":[],"findings":[]}""", """{"findings":[]} {}""", """{"findings":[$valid,$valid]}""",
            """{"findings":[${six.joinToString()}]}""") +
            badItems.map { """{"findings":[$valid,$it]}""" }
        for (response in responses) {
            every { ai.complete(any(), any(), any()) } returns response
            assertNull(reviews.review(experiment, "요약", "", displays), response)
        }
    }

    @Test
    fun `bad inputs unsupported experiments and an unavailable provider make no paid requests`() {
        for (bad in listOf("", "null", "{}", "[]", "[1,2]", """["a"]""", """["a",null]""", """["a","b"] []""",
            """["a","b","c"]""", """["a","${"x".repeat(501)}"]""", " ".repeat(36_100) + displays)) {
            assertThrows(IllegalArgumentException::class.java) { reviews.review(experiment, "요약", "", bad) }
        }
        for ((screen, intent) in listOf(" " to "", "x".repeat(201) to "", "요약" to "x".repeat(256))) {
            assertThrows(IllegalArgumentException::class.java) { reviews.review(experiment, screen, intent, displays) }
        }
        every { ai.status } returns ResultAiStatus(AiAvailability.LOCAL_ONLY)
        assertNull(reviews.review(experiment, "요약", "", displays))
        every { ai.status } returns ResultAiStatus(AiAvailability.READY)
        experiment.variants.first().settingsJson = "x".repeat(16_384)
        assertNull(reviews.review(experiment, "요약", "", displays))
        experiment.featureKey = null
        assertThrows(IllegalArgumentException::class.java) { reviews.review(experiment, "요약", "의도", """[""," "]""") }
        verify(exactly = 0) { ai.complete(any(), any(), any()) }
    }
}
