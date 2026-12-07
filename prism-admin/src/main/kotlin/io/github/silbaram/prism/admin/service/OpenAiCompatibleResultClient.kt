package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.util.concurrent.TimeUnit

// The original Chat Completions request preserves compatibility with configured gateways.
internal class OpenAiCompatibleResultClient(private val apiKey: String, private val model: String,
                                           private val endpoint: URI) : ResultAiClient {
    private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build()

    override fun complete(systemPrompt: String, payload: String, maxOutputTokens: Int): String? {
        val messages = listOf(mapOf("role" to "system", "content" to systemPrompt),
            mapOf("role" to "user", "content" to payload))
        val body = mapper.writeValueAsBytes(mapOf("model" to model, "messages" to messages,
            "response_format" to mapOf("type" to "json_object"), "max_completion_tokens" to maxOutputTokens,
            "store" to false))
        val request = HttpRequest.newBuilder(endpoint).timeout(RESULT_AI_TIMEOUT)
            .header("Authorization", "Bearer $apiKey").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val pending = client.sendAsync(request) { BoundedResponseBody(RESULT_AI_MAX_RESPONSE_BYTES) }
        val response = try { pending.get(RESULT_AI_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS) }
            finally { if (!pending.isDone) pending.cancel(true) }
        if (response.statusCode() != 200) return null
        val choice = mapper.readTree(response.body()).path("choices").path(0)
        if (choice.path("finish_reason").asText() != "stop") return null
        return choice.path("message").path("content").textValue()
    }

    override fun close() { client.shutdownNow() }
}
