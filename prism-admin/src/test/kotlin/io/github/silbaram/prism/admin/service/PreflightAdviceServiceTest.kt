package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

class PreflightAdviceServiceTest {
    @Test
    fun `AI can reorder findings without receiving experiment details or hiding checks`() {
        val ai = mockk<ExperimentAiClient>()
        every { ai.configured } returns true
        every { ai.providerLabel } returns "OpenAI 호환"
        val variants = PreflightCheck(PreflightArea.VARIANTS, PreflightFinding.MATCHING_VALUES, "private variant")
        val goal = PreflightCheck(PreflightArea.GOAL_EVENT, PreflightFinding.GOAL_UNSEEN, "private event")
        val qa = PreflightCheck(PreflightArea.QA, PreflightFinding.QA_COMPLETE)
        val report = ExperimentPreflight(ExperimentEntity(key = "private experiment", description = ""),
            LocalDateTime.of(2026, 12, 8, 1, 0), listOf(variants, goal, qa))
        val service = PreflightAdviceService(ai)
        val calls = mutableListOf<String>()
        every { ai.complete(any(), capture(calls), 160) } returnsMany listOf(
            """{"priorities":["GOAL_UNSEEN","MATCHING_VALUES"]}""",
            """{"priorities":["GOAL_UNSEEN","GOAL_UNSEEN"]}"""
        )

        val accepted = service.prioritize(report)
        assertEquals(ExplanationSource.AI_ASSISTED, accepted.source)
        assertEquals(listOf(goal, variants), accepted.checks)
        assertEquals(jacksonObjectMapper().readTree("""{"findings":["MATCHING_VALUES","GOAL_UNSEEN"]}"""),
            jacksonObjectMapper().readTree(calls.single()))
        val rejected = service.prioritize(report)
        assertEquals(ExplanationSource.MODEL_UNAVAILABLE, rejected.source)
        assertEquals(listOf(variants, goal), rejected.checks)
        assertEquals(ExplanationSource.LOCAL, service.prioritize(report.copy(checks = listOf(qa))).source)
        verify(exactly = 2) { ai.complete(any(), any(), 160) }
    }
}
