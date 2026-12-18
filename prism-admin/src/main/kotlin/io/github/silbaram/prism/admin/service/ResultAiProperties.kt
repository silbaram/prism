package io.github.silbaram.prism.admin.service

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("prism.results-ai")
class ResultAiProperties(
    val provider: String = "openai",
    val openai: Connection = Connection(),
    val anthropic: Connection = Connection(),
    val gemini: Connection = Connection(),
    val minGroupUsers: Int = 10
) {
    init {
        require(minGroupUsers >= 2) { "PRISM_RESULTS_AI_MIN_GROUP_USERS must be at least 2" }
    }

    class Connection(val apiKey: String = "", val model: String = "", val endpoint: String = "")
}
