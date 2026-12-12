package io.github.silbaram.prism.infrastructure.persistence.jpa.config

import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/** Bind once before web traffic and scheduled jobs start. Never relabel an existing installation. */
@Component
class DatabaseEnvironment(
    private val jdbc: JdbcTemplate,
    @param:Value("\${prism.environment:}") private val configured: String,
    @param:Value("\${prism.admin.environment:}") private val adminStage: String,
    @param:Value("\${prism.installation-id:default}") private val installation: String
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        val stage = configured.ifBlank { adminStage }.ifBlank { "development" }.lowercase()
        require(stage in setOf("development", "staging", "production") &&
            (adminStage.isBlank() || adminStage.equals(stage, ignoreCase = true))) {
            "Set PRISM_ENVIRONMENT consistently on Admin and API"
        }
        require(installation.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid PRISM_INSTALLATION_ID" }
        fun identity() = jdbc.query("SELECT stage, installation_id FROM prism_installation WHERE id = 1") { row, _ ->
            row.getString(1) to row.getString(2)
        }.singleOrNull()
        if (identity() == null) {
            try {
                jdbc.update("INSERT INTO prism_installation(id, stage, installation_id) VALUES (1, ?, ?)", stage, installation)
            } catch (_: DuplicateKeyException) {
                // API and Admin may race on the first boot. Verify the winning row below.
            }
        }
        check(identity() == (stage to installation)) {
            "Database belongs to another Prism environment or installation. Check the datasource and deployment settings."
        }
    }
}
