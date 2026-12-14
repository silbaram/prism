package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.service.AnalysisPlanService
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.FrontendBriefReviewService
import io.github.silbaram.prism.admin.service.FrontendSuggestionService
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SdkGuideControllerTest {
    private val experiments = mockk<ExperimentService>()
    private val plans = mockk<AnalysisPlanService>()
    private val suggestions = mockk<FrontendSuggestionService>()
    private val reviews = mockk<FrontendBriefReviewService>()
    private val controller = SdkGuideController(experiments, mockk(), mockk(), mockk(), mockk(), plans, suggestions, reviews)
    private val experiment = ExperimentEntity(key = "checkout", description = "", goalEventName = "paid", editVersion = 7)

    @Test
    fun `both AI actions discard results if the experiment changes during generation`() {
        every { experiments.getExperimentWithVariants(1) } returns experiment
        every { plans.controlVariant(1) } returns "B"
        every { experiments.isCurrentVersion(1, 7) } returns false
        every { suggestions.suggest(experiment, "checkout", "price", "B") } returns listOf("변경", "유지")
        every { reviews.review(experiment, "checkout", "price", any()) } returns emptyList()

        assertEquals(409, controller.suggest(1, 7, "checkout", "price").statusCode.value())
        assertEquals(409, controller.review(1, 7, "checkout", "price", "[]").statusCode.value())
        verify(exactly = 1) { suggestions.suggest(experiment, "checkout", "price", "B") }
        verify(exactly = 1) { reviews.review(experiment, "checkout", "price", any()) }
    }
}
