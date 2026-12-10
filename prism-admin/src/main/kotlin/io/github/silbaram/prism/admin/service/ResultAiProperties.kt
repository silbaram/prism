package io.github.silbaram.prism.admin.service

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("prism.results-ai")
class ResultAiProperties(
    val provider: String = "openai",
    val openai: Connection = Connection(),
    val anthropic: Connection = Connection(),
    val gemini: Connection = Connection()
) {
    class Connection(val apiKey: String = "", val model: String = "", val endpoint: String = "")
}
