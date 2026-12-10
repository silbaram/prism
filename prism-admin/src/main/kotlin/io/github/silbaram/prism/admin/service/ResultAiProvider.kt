package io.github.silbaram.prism.admin.service

import com.anthropic.core.RequestOptions
import com.anthropic.core.http.HttpClient as AnthropicHttpClient
import com.anthropic.core.http.HttpRequest as AnthropicHttpRequest
import com.google.genai.Client
import com.google.genai.types.ClientOptions
import com.google.genai.types.HttpOptions
import com.google.genai.types.HttpRetryOptions
import io.micrometer.observation.ObservationRegistry
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.anthropic.AnthropicSetup
import org.springframework.ai.anthropic.http.okhttp.AnthropicHttpClientBuilderCustomizer
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatOptions
import org.springframework.core.retry.RetryPolicy
import org.springframework.core.retry.RetryTemplate
import java.io.IOException
import java.net.URI
import java.time.Duration

internal val RESULT_AI_TIMEOUT: Duration = Duration.ofSeconds(8)
internal const val RESULT_AI_MAX_RESPONSE_BYTES = 32_768

enum class AiAvailability(val fallback: ExplanationSource) {
    LOCAL_ONLY(ExplanationSource.LOCAL),
    INVALID(ExplanationSource.CONFIGURATION_ERROR),
    READY(ExplanationSource.MODEL_UNAVAILABLE)
}

/** Safe to expose in the Admin model. Credentials and endpoint details stay on the server. */
data class ResultAiStatus(val availability: AiAvailability, val providerLabel: String? = null) {
    val ready: Boolean get() = availability == AiAvailability.READY
    fun source(assisted: Boolean) = if (assisted) ExplanationSource.AI_ASSISTED else availability.fallback
}

internal class ResolvedResultAi(val status: ResultAiStatus, val createClient: (() -> ResultAiClient)? = null)

internal enum class ResultAiProvider(
    private val label: String,
    private val defaultModel: String,
    private val defaultEndpoint: String,
    private val settings: (ResultAiProperties) -> ResultAiProperties.Connection,
    private val connect: (String, String, URI) -> ResultAiClient
) {
    OPENAI("OpenAI 호환", "gpt-4.1-mini", "https://api.openai.com/v1/chat/completions",
        ResultAiProperties::openai, ::OpenAiCompatibleResultClient),
    ANTHROPIC("Anthropic", "claude-haiku-4-5-20251001", "https://api.anthropic.com",
        ResultAiProperties::anthropic, ::anthropicResultClient),
    GEMINI("Google Gemini", "gemini-3.5-flash", "https://generativelanguage.googleapis.com",
        ResultAiProperties::gemini, ::geminiResultClient);

    companion object {
        fun resolve(properties: ResultAiProperties): ResolvedResultAi {
            val name = properties.provider.trim()
            if (name.equals("disabled", ignoreCase = true)) return ResolvedResultAi(ResultAiStatus(AiAvailability.LOCAL_ONLY))
            val provider = entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: return ResolvedResultAi(ResultAiStatus(AiAvailability.INVALID))
            val settings = provider.settings(properties)
            val uri = try { URI.create(settings.endpoint.ifBlank { provider.defaultEndpoint }) }
                catch (_: IllegalArgumentException) { null }
            val loopback = uri?.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1", "[::1]")
            if (uri?.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null ||
                (uri.port != -1 && uri.port !in 1..65535) || (uri.scheme != "https" && !loopback)) return ResolvedResultAi(ResultAiStatus(AiAvailability.INVALID))
            if (settings.apiKey.isBlank()) return ResolvedResultAi(ResultAiStatus(AiAvailability.LOCAL_ONLY))
            return ResolvedResultAi(ResultAiStatus(AiAvailability.READY, provider.label)) {
                provider.connect(settings.apiKey, settings.model.ifBlank { provider.defaultModel }, uri)
            }
        }
    }
}

internal interface ResultAiClient : AutoCloseable {
    fun complete(systemPrompt: String, payload: String, maxOutputTokens: Int): String?
}

private class SpringAiResultClient(
    private val model: ChatModel,
    private val finishReason: String,
    private val chatOptions: (Int) -> ChatOptions,
    private val closeClient: () -> Unit
) : ResultAiClient {
    override fun complete(systemPrompt: String, payload: String, maxOutputTokens: Int): String? {
        val results = model.call(Prompt(listOf(SystemMessage(systemPrompt), UserMessage(payload)), chatOptions(maxOutputTokens))).results
        if (results.isEmpty() || results.any {
            !it.metadata.finishReason.equals(finishReason, ignoreCase = true) || it.output.hasToolCalls()
        }) return null
        val content = results.filterNot { it.output.metadata[GoogleGenAiChatModel.THOUGHT_METADATA_KEY] == true }
            .joinToString("") { it.output.text.orEmpty() }
        return content.trim().removeSurrounding("```json\n", "\n```")
    }

    override fun close() = closeClient()
}

private fun anthropicResultClient(apiKey: String, model: String, uri: URI): ResultAiClient {
    val boundedResponse = AnthropicHttpClientBuilderCustomizer { it.interceptor(limitResultResponse) }
    val sdk = AnthropicSetup.setupSyncClient(uri.toString().trimEnd('/'), apiKey, RESULT_AI_TIMEOUT, 0,
        null, null, ObservationRegistry.NOOP, null, null, listOf(boundedResponse))
    val http = sdk.options().httpClient
    val client = sdk.withOptions { options ->
        options.httpClient(object : AnthropicHttpClient by http {
            override fun execute(request: AnthropicHttpRequest, requestOptions: RequestOptions) =
                http.execute(request, requestOptions.toBuilder().followRedirects(false).build())

            override fun executeAsync(request: AnthropicHttpRequest, requestOptions: RequestOptions) =
                http.executeAsync(request, requestOptions.toBuilder().followRedirects(false).build())
        })
    }
    val options = AnthropicChatOptions.builder().model(model).timeout(RESULT_AI_TIMEOUT).build()
    val chat = AnthropicChatModel.builder().anthropicClient(client).anthropicClientAsync(client.async())
        .options(options).build()
    return SpringAiResultClient(chat, "end_turn", { options.mutate().maxTokens(it).build() }, client::close)
}

private fun geminiResultClient(apiKey: String, model: String, uri: URI): ResultAiClient {
    val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(Duration.ofSeconds(2)).callTimeout(RESULT_AI_TIMEOUT).addInterceptor(limitResultResponse).build()
    val httpOptions = HttpOptions.builder().baseUrl(uri.toString().trimEnd('/')).apiVersion("v1beta")
        .timeout(RESULT_AI_TIMEOUT.toMillis().toInt()).retryOptions(HttpRetryOptions.builder().attempts(1)).build()
    val client = Client.builder().vertexAI(false).apiKey(apiKey).httpOptions(httpOptions)
        .clientOptions(ClientOptions.builder().customHttpClient(http).build()).build()
    val options = GoogleGenAiChatOptions.builder().model(model).responseMimeType("application/json").build()
    val chat = GoogleGenAiChatModel.builder().genAiClient(client).options(options)
        .retryTemplate(RetryTemplate(RetryPolicy.withMaxRetries(0))).build()
    return SpringAiResultClient(chat, "STOP", { options.mutate().maxOutputTokens(it).build() }, client::close)
}

private val limitResultResponse = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    try {
        if (response.peekBody(RESULT_AI_MAX_RESPONSE_BYTES + 1L).bytes().size > RESULT_AI_MAX_RESPONSE_BYTES) {
            throw IOException("Result AI response exceeds the configured limit")
        }
        response
    } catch (exception: IOException) {
        response.close()
        throw exception
    }
}
