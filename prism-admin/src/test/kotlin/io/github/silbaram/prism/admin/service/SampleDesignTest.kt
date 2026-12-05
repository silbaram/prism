package io.github.silbaram.prism.admin.service

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SampleDesignTest {
    private val input = SampleDesignInput("결제 화면을 단순화하면 구매 전환율이 오른다.", 10.0, 1.0, 80, 1000, 7)
    private val even = listOf("A" to 50, "B" to 50)

    @Test fun `equal allocation matches the published two-proportion normal approximation`() {
        val design = calculateSampleDesign(input, even, "A", 24, 12)
        assertEquals(mapOf("A" to 14751L, "B" to 14751L), design.targets)
        assertEquals(30L, design.recruitmentDays)
        assertEquals(756L, design.estimatedResultHours)
    }

    @Test fun `unequal allocation follows the configured ratio and the minimum calendar period`() {
        val design = calculateSampleDesign(input.copy(dailyUsers = 100_000, powerPercent = 90),
            listOf("A" to 80, "B" to 20), "A", 12, 6)
        assertEquals(4.0, design.targets.getValue("A").toDouble() / design.targets.getValue("B"), 0.001)
        assertEquals(1L, design.recruitmentDays)
        assertEquals(186L, design.estimatedResultHours)
        assertTrue(calculateSampleDesign(input.copy(effectPoints = -1.0), even, "A", 24, 0).targets.getValue("A") <
            calculateSampleDesign(input, even, "A", 24, 0).targets.getValue("A"))
    }

    @Test fun `invalid rates supported powers and unusable target sizes are rejected`() {
        listOf(input.copy(baselinePercent = 0.0), input.copy(baselinePercent = 99.0),
            input.copy(effectPoints = 0.0), input.copy(effectPoints = 0.000000001),
            input.copy(effectPoints = -10.0), input.copy(effectPoints = Double.POSITIVE_INFINITY),
            input.copy(powerPercent = 95), input.copy(dailyUsers = 0), input.copy(minimumDays = 0))
            .forEach { assertThrows(IllegalArgumentException::class.java) { calculateSampleDesign(it, even, "A", 24, 0) } }
        assertThrows(IllegalArgumentException::class.java) {
            calculateSampleDesign(input, listOf("A" to 50, "B" to 30, "C" to 20), "A", 24, 0)
        }
    }
}
