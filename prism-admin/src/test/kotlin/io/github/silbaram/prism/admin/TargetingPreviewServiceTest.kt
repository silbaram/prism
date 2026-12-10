package io.github.silbaram.prism.admin

import io.github.silbaram.prism.admin.service.TargetingPreviewService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class TargetingPreviewServiceTest {
    private val preview = TargetingPreviewService()

    @Test fun `integral samples retain precision across JVM boundaries`() {
        val value = "9223372036854775808"
        val context = preview.attributes("""{"count":$value}""")
        assertEquals(BigDecimal(value), context.attributes["count"])
        assertTrue(preview.evaluate(listOf("""prism:v1:{"attribute":"count","op":"eq","value":$value}"""), context).matched)
    }

    @Test fun `long decimals and large integers remain exact for portable targeting rules`() {
        val decimal = "0.12345678901234567890123456789"
        val context = preview.attributes("""{"amount":$decimal,"id":9007199254740993}""")
        assertEquals(BigDecimal(decimal), context.attributes["amount"])
        assertEquals(BigDecimal("9007199254740993"), context.attributes["id"])
        assertTrue(preview.evaluate(listOf("""prism:v1:{"all":[{"attribute":"amount","op":"eq","value":$decimal},{"attribute":"id","op":"eq","value":9007199254740993}]}"""), context).matched)
    }

    @Test fun `numeric range checks still reject oversized integers and extreme decimal scales`() {
        for (number in listOf("9".repeat(257), "1e-1025", "1e1025")) {
            assertThrows(IllegalArgumentException::class.java) { preview.attributes("""{"value":$number}""") }
        }
    }
}
