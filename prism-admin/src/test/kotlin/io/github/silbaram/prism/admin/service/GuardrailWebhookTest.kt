package io.github.silbaram.prism.admin.service

import com.sun.net.httpserver.HttpServer
import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GuardrailWebhookTest {
    @Test fun `shared receivers distinguish projects environments installations and alert types across retries`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                keys.add(it.requestHeaders.getFirst("Idempotency-Key"))
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val guardrail = GuardrailNotification(1, "checkout", "failure", "oncall", "B", "A", 10,
                BigDecimal.ONE, 0, 10, 1, 10, "2026-01-01T00:00:00Z", guardrailAlertPath(1, 1))
            val quality = QualityNotification(1, "checkout", "oncall", "delay", guardrail.detectedAt, "/quality")
            val scopes = listOf(ProjectScope("shop", "production", "one"), ProjectScope("shop", "staging", "one"),
                ProjectScope("shop", "production", "two"), ProjectScope("store", "production", "one"),
                ProjectScope("default", "production", "one"), ProjectScope("default", "production", "two"))
            for (scope in scopes) {
                val webhook = GuardrailWebhook("http://127.0.0.1:${server.address.port}/", "", project = scope)
                repeat(2) {
                    assertTrue(webhook.deliver(guardrail))
                    assertTrue(webhook.deliver(quality))
                }
            }
            assertEquals(scopes.size * 2, keys.distinct().size)
            assertTrue(keys.chunked(4).all { it.take(2) == it.drop(2) })
        } finally {
            server.stop(0)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 503])
    fun `delivery observes the status even if the receiver never finishes the body`(status: Int) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = CountDownLatch(1)
        val finishBody = CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                it.sendResponseHeaders(status, 0)
                it.responseBody.write(1)
                it.responseBody.flush()
                received.countDown()
                finishBody.await(10, TimeUnit.SECONDS)
            }
        }
        server.start()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val webhook = GuardrailWebhook("http://127.0.0.1:${server.address.port}/", "")
            val alert = GuardrailNotification(1, "checkout", "failure", "oncall", "B", "A", 10,
                BigDecimal.ONE, 0, 10, 1, 10, "2026-01-01T00:00:00Z", guardrailAlertPath(1, 1))
            val delivery = executor.submit<Boolean> { webhook.deliver(alert) }
            assertTrue(received.await(5, TimeUnit.SECONDS))
            assertEquals(status == 200, delivery.get(3, TimeUnit.SECONDS))
        } finally {
            finishBody.countDown()
            executor.shutdownNow()
            server.stop(0)
        }
    }
}
