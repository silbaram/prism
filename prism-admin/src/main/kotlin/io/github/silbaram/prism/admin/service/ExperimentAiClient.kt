package io.github.silbaram.prism.admin.service

import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Service
import java.util.concurrent.Semaphore

@Service
class ExperimentAiClient(properties: ResultAiProperties) {
    private val configuration = ResultAiProvider.resolve(properties)
    val minGroupUsers = properties.minGroupUsers
    val status get() = configuration.status
    private val client = lazy { configuration.createClient?.invoke() }
    private val capacity = Semaphore(3)

    internal fun complete(systemPrompt: String, payload: String, maxOutputTokens: Int): String? {
        if (!status.ready || !capacity.tryAcquire()) return null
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
