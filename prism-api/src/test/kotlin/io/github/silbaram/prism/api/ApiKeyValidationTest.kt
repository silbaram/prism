package io.github.silbaram.prism.api

import io.github.silbaram.prism.api.security.ApiSecurityConfiguration
import io.github.silbaram.prism.sdk.PrismClientOptions
import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.security.config.annotation.web.builders.HttpSecurity

class ApiKeyValidationTest {
    @Test fun `API security cannot start with missing empty rotation or short keys`() {
        val security = ApiSecurityConfiguration()
        val http = mockk<HttpSecurity>()
        listOf("", "short", "valid-test-api-key-0123456789abcdef,").forEach { keys ->
            assertThrows(IllegalArgumentException::class.java) { security.apiSecurity(http, keys) }
        }
    }
    @Test fun `project keys cannot move between installations or be registered with a broader permission`() {
        val shop = ProjectScope("shop", "production", "one")
        val sdk = "prism.shop.production.one.sdk." + "x".repeat(40)
        assertTrue(shop.accepts(sdk, "sdk"))
        assertNotEquals(shop.channel("events"), ProjectScope("other", "production", "one").channel("events"))
        for (invalid in listOf(sdk.replace("shop", "other"), sdk.replace("production", "staging"),
            sdk.replace("one", "two"), sdk.replace("sdk", "events"), "x".repeat(40))) {
            assertThrows(IllegalArgumentException::class.java) {
                ApiSecurityConfiguration().apiSecurity(mockk(), invalid, project = shop)
            }
        }
        assertFalse(ProjectScope().accepts(sdk, "sdk"))
        assertThrows(IllegalArgumentException::class.java) { ProjectScope("shop") }
        assertThrows(IllegalArgumentException::class.java) { ProjectScope("bad.name", "production", "one") }
    }

    @Test fun `SDK keys are redacted and cannot inject additional headers`() {
        val key = "valid-test-api-key-0123456789abcdef"
        assertFalse(PrismClientOptions(apiKey = key).toString().contains(key))
        assertThrows(IllegalArgumentException::class.java) { PrismClientOptions(apiKey = "$key\r\nInjected: true") }
    }
}
