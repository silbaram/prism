package io.github.silbaram.prism.api

import io.github.silbaram.prism.api.persistence.RemoteExposure
import io.github.silbaram.prism.api.persistence.RemoteExposureStore
import io.github.silbaram.prism.api.persistence.RemoteExposureWriter
import io.github.silbaram.prism.api.traffic.application.port.out.AssignmentDefinition
import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.core.model.Variant
import io.github.silbaram.prism.api.traffic.AssignmentBusy
import io.github.silbaram.prism.api.traffic.AssignmentLimits
import io.github.silbaram.prism.api.traffic.Rejection
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import java.time.Duration
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RemoteExposureWriterTest {
    private val registry = SimpleMeterRegistry()
    private val definition = AssignmentDefinition(Experiment("test", listOf(Variant("A", 100))), null)

    private fun awaitQueue(size: Int) {
        val gauge = registry.get("prism.assignment.queued").gauge()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (gauge.value() != size.toDouble() && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(size.toDouble(), gauge.value())
    }

    @Test fun `busy writers share commits keep generated IDs and isolate a rejected row`() {
        val store = mockk<RemoteExposureStore>()
        val writer = RemoteExposureWriter(store, AssignmentLimits(queueTimeout = Duration.ofSeconds(10)), registry)
        val entered = Semaphore(0)
        val release = CountDownLatch(1)
        val grouped = AtomicInteger()
        every { store.insert(any()) } answers {
            val rows = firstArg<List<RemoteExposure>>()
            if (rows.first().user.startsWith("busy")) {
                entered.release()
                check(release.await(15, TimeUnit.SECONDS))
                listOf(1L)
            } else {
                if (rows.size > 1) grouped.incrementAndGet()
                if (rows.any { it.user == "reject" }) throw DataIntegrityViolationException("fixture")
                rows.map { it.user.toLong() }
            }
        }
        val workers = mutableListOf<Thread>()
        fun submit(user: String): FutureTask<Long> {
            val task = FutureTask { writer.recordImpression(definition, "A", user) }
            workers.add(thread { task.run() })
            return task
        }
        try {
            val first = List(4) { i ->
                submit("busy-$i").also { assertTrue(entered.tryAcquire(5, TimeUnit.SECONDS)) }
            }
            val queued = listOf("13", "reject", "27").map(::submit)
            awaitQueue(3)
            assertTrue((first + queued).none { it.isDone })
            release.countDown()
            assertEquals(13L, queued.first().get(5, TimeUnit.SECONDS))
            assertThrows(ExecutionException::class.java) { queued[1].get(5, TimeUnit.SECONDS) }
            assertEquals(27L, queued.last().get(5, TimeUnit.SECONDS))
            assertEquals(1, grouped.get())
            assertTrue(first.all { it.get(5, TimeUnit.SECONDS) == 1L })
        } finally {
            release.countDown()
            workers.forEach { it.join(5000) }
        }
    }

    @Test fun `a full queue cannot bypass the writer and interrupted unclaimed work is discarded`() {
        val store = mockk<RemoteExposureStore>()
        val writer = RemoteExposureWriter(store, AssignmentLimits(writers = 1, queueCapacity = 1,
            queueTimeout = Duration.ofSeconds(10)), registry)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { store.insert(any()) } answers {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            listOf(7L)
        }
        val first = FutureTask { writer.recordImpression(definition, "A", "first") }
        val owner = thread { first.run() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val pending = FutureTask {
                val failure = assertThrows(AssignmentBusy::class.java) {
                    writer.recordImpression(definition, "A", "waiting")
                }
                assertTrue(Thread.currentThread().isInterrupted)
                failure.reason
            }
            val waiter = thread { pending.run() }
            awaitQueue(1)
            assertEquals(Rejection.QUEUE_FULL, assertThrows(AssignmentBusy::class.java) {
                writer.recordImpression(definition, "A", "extra")
            }.reason)
            waiter.interrupt()
            assertEquals(Rejection.INTERRUPTED, pending.get(5, TimeUnit.SECONDS))
            awaitQueue(0)
        } finally {
            release.countDown()
            owner.join(5000)
        }
        assertEquals(7L, first.get(1, TimeUnit.SECONDS))
        io.mockk.verify(exactly = 1) { store.insert(any()) }
    }

    @Test fun `claimed requests finish after the deadline without expiring or retrying blocked writes`() {
        val store = mockk<RemoteExposureStore>()
        val writer = RemoteExposureWriter(store, AssignmentLimits(writers = 1,
            queueTimeout = Duration.ofMillis(500)), registry)
        val entered = Semaphore(0)
        val release = Semaphore(0)
        val batches = ConcurrentLinkedQueue<List<String>>()
        every { store.insert(any()) } answers {
            val rows = firstArg<List<RemoteExposure>>()
            batches.add(rows.map { it.user })
            entered.release()
            check(release.tryAcquire(10, TimeUnit.SECONDS))
            if (rows.size > 1) throw org.springframework.dao.CannotAcquireLockException("fixture")
            listOf(1L)
        }
        val pool = Executors.newFixedThreadPool(4)
        fun submit(name: String) = pool.submit<Long> { writer.recordImpression(definition, "A", name) }
        try {
            val owner = submit("owner")
            assertTrue(entered.tryAcquire(5, TimeUnit.SECONDS))
            val peers = listOf(submit("a"), submit("b"))
            awaitQueue(2)
            release.release()
            assertEquals(1L, owner.get(5, TimeUnit.SECONDS))
            assertTrue(entered.tryAcquire(5, TimeUnit.SECONDS))
            val late = submit("late")
            val timeout = assertThrows(ExecutionException::class.java) { late.get(5, TimeUnit.SECONDS) }
            assertEquals(Rejection.QUEUE_TIMEOUT, (timeout.cause as AssignmentBusy).reason)
            assertTrue(peers.none { it.isDone })
            release.release()
            for (peer in peers) {
                val failure = assertThrows(ExecutionException::class.java) { peer.get(5, TimeUnit.SECONDS) }
                assertEquals(Rejection.WRITE_CONTENTION, (failure.cause as AssignmentBusy).reason)
            }
            assertEquals(2, batches.size)
            assertEquals(setOf("owner", "a", "b"), batches.flatten().toSet())
            awaitQueue(0)
            assertEquals(0.0, registry.get("prism.assignment.writers").gauge().value())
        } finally {
            release.release(5)
            pool.shutdownNow()
        }
    }

    @Test fun `a commit with unknown outcome is not replayed`() {
        val store = mockk<RemoteExposureStore>()
        val writer = RemoteExposureWriter(store, AssignmentLimits(queueTimeout = Duration.ofSeconds(10)), registry)
        every { store.insert(any()) } throws org.springframework.transaction.TransactionSystemException("fixture")
        assertThrows(org.springframework.transaction.TransactionSystemException::class.java) { writer.recordImpression(definition, "A", "one") }
        io.mockk.verify(exactly = 1) { store.insert(any()) }
    }
}
