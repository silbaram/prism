package io.github.silbaram.prism.infrastructure.persistence.jpa.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/** A process has exactly one data source, credential namespace and set of background jobs. */
@Component
class ProjectScope(
    @param:Value("\${prism.project:default}") val key: String = "default",
    @Value("\${prism.environment:\${prism.admin.environment:development}}") stage: String = "development",
    @Value("\${prism.installation-id:default}") installation: String = "default"
) {
    val named = key != "default"
    val installationScope = "$key.${stage.lowercase()}.$installation"
    val binding = if (named) installationScope else ""

    init {
        require(key.matches(Regex("[a-z][a-z0-9-]{0,31}"))) { "Invalid PRISM_PROJECT" }
        require(!named || installation != "default" && installation.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
            "Named projects require PRISM_INSTALLATION_ID"
        }
    }

    fun accepts(token: String, purpose: String): Boolean {
        if (!named) return !token.startsWith("prism.")
        val prefix = "prism.$binding.$purpose."
        return token.startsWith(prefix) && token.length >= prefix.length + 32
    }

    fun channel(name: String): String = if (named) "prism.$binding.$name" else name
}
