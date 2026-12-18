package io.github.silbaram.prism.core

import com.fasterxml.jackson.databind.ObjectMapper
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.VisualSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class VisualSettingsTest {
    private val schema = """{
        "title":{"default":"제목","visual":"heading"},
        "accent":{"default":"teal","visual":"tone","options":["teal","indigo"]},
        "offer":{"default":true,"visual":"showBanner"},
        "count":{"default":3}
    }"""

    @Test
    fun resolvesServiceNamesWithoutLeakingMetadata() {
        val fields = FeatureSettings.fields(schema)
        assertEquals(VisualSlot.HEADING, fields.getValue("title").visual)
        assertFalse(ObjectMapper().writeValueAsString(fields).contains("visual"))
        assertEquals(mapOf("title" to "새 제목", "accent" to "teal", "offer" to false, "count" to 3),
            FeatureSettings.resolve(fields, """{"title":"새 제목","offer":false}"""))
    }

    @Test
    fun registrationChecksEveryOptionAndRejectsDuplicateSlots() {
        listOf(
            """{"default":"x","visual":"html"}""",
            """{"default":"x","visual":null}""",
            """{"default":true,"visual":"button"}""",
            """{"default":"true","visual":"showBanner"}""",
            """{"default":"large","visual":"size"}""",
            """{"default":"wide","visual":"layout","options":["wide","custom"]}""",
            """{"default":"ok","visual":"heading","options":["ok","<b>"]}""",
            """{"default":"ok","visual":"heading"},"b":{"default":"ok","visual":"heading"}"""
        ).forEach { field ->
            assertFailsWith<IllegalArgumentException>(field) { FeatureSettings.fields("""{"a":$field}""") }
        }
    }

    @Test
    fun invalidOverridesCannotBypassEditor() {
        val fields = FeatureSettings.fields(schema)
        listOf("""{"title":" "}""", """{"title":"<svg>"}""", """{"title":"x\nx"}""",
            """{"title":"x\u202ex"}""", """{"title":"${"x".repeat(49)}"}""",
            """{"offer":1}""", """{"accent":"orange"}""", """{"selector":"body"}"""
        ).forEach { json ->
            assertFailsWith<IllegalArgumentException>(json) { FeatureSettings.resolve(fields, json) }
        }
    }
}
