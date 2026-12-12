package io.github.silbaram.prism.admin.security

import io.github.silbaram.prism.admin.exception.requireValidInput
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component

enum class DeploymentStage(val label: String) {
    DEVELOPMENT("개발"), STAGING("스테이징"), PRODUCTION("운영")
}

@Component
@ConfigurationProperties("prism.admin")
class AdminDeployment {
    var environment = DeploymentStage.DEVELOPMENT
    var links: Map<DeploymentStage, String> = emptyMap()
        set(value) {
            value.values.forEach {
                val uri = java.net.URI.create(it)
                require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null &&
                    (uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1")))) {
                    "Admin environment links require HTTPS without embedded credentials"
                }
            }
            field = value
        }
    var approverUsername = ""
    var approverPasswordHash = ""
    val production get() = environment == DeploymentStage.PRODUCTION
    val approver get() = SecurityContextHolder.getContext().authentication?.authorities
        ?.any { it.authority == "ROLE_APPROVER" } == true

    fun requireApproval() {
        requireValidInput(!production || approver) { "운영 환경에서는 실험 상세에서 별도 승인을 요청하세요." }
    }
}
