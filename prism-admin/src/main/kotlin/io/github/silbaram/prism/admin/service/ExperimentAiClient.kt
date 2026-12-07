package io.github.silbaram.prism.admin.service

import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Service
import java.util.concurrent.Semaphore

@Service
class ExperimentAiClient(properties: ResultAiProperties) {
    private val provider = ResultAiProvider.entries.firstOrNull { it.name.equals(properties.provider.trim(), ignoreCase = true) }
    private val connection = when (provider) {
        ResultAiProvider.OPENAI -> ResultAiProperties.Connection(properties.apiKey, properties.model, properties.endpoint)
        ResultAiProvider.ANTHROPIC -> properties.anthropic
        ResultAiProvider.GEMINI -> properties.gemini
        else -> null
    }
    val configured get() = connection?.apiKey?.isNotBlank() == true || provider == null
    val providerLabel get() = provider?.label
    private val client = lazy { connection?.let { provider?.connect(it.apiKey, it.model, it.endpoint) } }
    private val capacity = Semaphore(3)

    internal fun complete(systemPrompt: String, payload: String, maxOutputTokens: Int): String? {
        if (!configured || !capacity.tryAcquire()) return null
        try {
            return client.value?.complete(systemPrompt, payload, maxOutputTokens)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) { /* Local fallback avoids exposing credentials or provider payloads. */ }
        finally { capacity.release() }
        return null
    }

    @PreDestroy fun close() {
        if (client.isInitialized()) client.value?.close()
    }
}
