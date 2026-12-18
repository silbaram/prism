package io.github.silbaram.prism.admin

import io.github.silbaram.prism.admin.security.AdminSecurityConfiguration
import io.github.silbaram.prism.admin.security.AdminDeployment
import io.github.silbaram.prism.admin.security.DeploymentStage
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AdminCredentialValidationTest {
    @Test fun `missing credentials and plaintext passwords cannot configure an admin login`() {
        val security = AdminSecurityConfiguration()
        assertThrows(IllegalArgumentException::class.java) { security.users("", "", "", "", AdminDeployment()) }
        assertThrows(IllegalArgumentException::class.java) { security.users("admin", "plaintext-password", "", "", AdminDeployment()) }
    }

    @Test fun `credentials must be issued for the selected project and installation`() {
        val scope = io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope("shop", "staging", "one")
        val valid = "\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS"
        for (binding in listOf("", "news.staging.one", "shop.production.one", "shop.staging.two")) {
            assertThrows(IllegalArgumentException::class.java) {
                AdminSecurityConfiguration().bootstrap("operator", valid, "", "", binding, scope, AdminDeployment())
            }
        }
    }

    @Test fun `production requires a separate reviewer with a valid hash`() {
        val security = AdminSecurityConfiguration()
        val valid = "\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS"
        val deployment = AdminDeployment().apply { environment = DeploymentStage.PRODUCTION }
        fun configure() = security.users("writer", valid, "reader", valid, deployment)
        deployment.approverUsername = "reviewer"
        assertThrows(IllegalArgumentException::class.java) { configure() }
        deployment.approverPasswordHash = valid
        for (reserved in listOf("", "WRITER", "Reader")) {
            deployment.approverUsername = reserved
            assertThrows(IllegalArgumentException::class.java) { configure() }
        }
        deployment.approverUsername = "reviewer"
        assertEquals("ROLE_APPROVER", configure().loadUserByUsername("reviewer").authorities.single().authority)
        assertThrows(IllegalArgumentException::class.java) {
            deployment.links = mapOf(DeploymentStage.STAGING to "https://user:secret@example.test")
        }
    }

    @Test fun `malformed BCrypt costs and alphabet fail during configuration`() {
        val security = AdminSecurityConfiguration()
        val valid = "\$2b\$04\$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS"
        listOf(valid.replace("\$04\$", "\$00\$"), valid.replace("\$04\$", "\$32\$"),
            valid.dropLast(1) + "!").forEach { hash ->
            assertThrows(IllegalArgumentException::class.java) { security.users("admin", hash, "", "", AdminDeployment()) }
            assertThrows(IllegalArgumentException::class.java) { security.users("admin", valid, "viewer", hash, AdminDeployment()) }
        }
    }
}
