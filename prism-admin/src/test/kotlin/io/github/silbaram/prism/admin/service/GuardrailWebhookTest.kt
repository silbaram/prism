package io.github.silbaram.prism.admin.service

import com.sun.net.httpserver.HttpServer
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
