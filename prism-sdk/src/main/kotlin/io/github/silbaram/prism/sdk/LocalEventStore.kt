package io.github.silbaram.prism.sdk

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.common.rest.dto.event.EventStatus
import org.h2.mvstore.MVMap
import org.h2.mvstore.MVStore
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/** One directory per backend instance. All calls are serialized by the client's queue monitor. */
internal class LocalEventStore private constructor(private val store: MVStore, private val mapper: ObjectMapper) : AutoCloseable {
    private val pending = store.openMap<Long, String>("pending")
    private val exposures = store.openMap<String, String>("exposures")
    // Kafka admission removes the event from the retry queue before it is visible in MySQL.
    // Keep only the latest unconfirmed ID per identity, never a second copy of the payload.
    private val unconfirmed = store.openMap<String, String>("unconfirmed")
    private val population = store.openMap<String, String>("population")
    private val positions = mutableMapOf<String, Long>()
    private var sequence = if (pending.isEmpty()) 0L else pending.lastKey()
    var failed = false
        private set

    companion object {
        fun open(directory: Path, endpoint: String, mapper: ObjectMapper, capacity: Int = Int.MAX_VALUE, restore: (ClientEvent) -> Unit): LocalEventStore {
            val file = Files.createDirectories(directory).resolve("prism-events.mv")
            val store = MVStore.Builder().fileName(file.toString()).autoCommitDisabled().open()
            try {
                val owner = store.openMap<String, String>("owner")
                val previous = owner.putIfAbsent("endpoint", endpoint)
                require(previous == null || previous == endpoint) { "Event directory belongs to another Prism endpoint" }
                val result = LocalEventStore(store, mapper)
                require(result.pending.sizeAsLong() <= capacity) {
                    "Stored events exceed eventQueueCapacity. Raise capacity to at least ${result.pending.sizeAsLong()} and drain the queue."
                }
                result.pending.forEach { (position, json) ->
                    val event = mapper.readValue<ClientEvent>(json)
                    result.positions[event.eventId] = position
                    restore(event)
                }
                return result
            } catch (failure: Throwable) {
                store.closeImmediately()
                throw failure
            }
        }
    }

    // Never reuse a possibly half-written index or silently fall back to volatile storage.
    private inline fun <T> access(operation: () -> T): T? {
        if (failed) return null
        return try {
            operation()
        } catch (failure: Exception) {
            failed = true
            LoggerFactory.getLogger(LocalEventStore::class.java).error(
                "Prism event storage unavailable ({}). Check disk health and restart the client.", failure.javaClass.simpleName)
            runCatching { store.closeImmediately() }
            null
        }
    }

    private fun identity(user: String, experiment: String) = "${experiment.length}:$experiment$user"
    fun exposure(user: String, experiment: String): ClientEvent? = access {
        exposures[identity(user, experiment)]?.let { mapper.readValue<ClientEvent>(it) }
    }
    fun queuedExposure(user: String, experiment: String): ClientEvent? = access {
        val key = identity(user, experiment)
        val id = unconfirmed[key] ?: return@access null
        exposures[key]?.let { mapper.readValue<ClientEvent>(it) }?.takeIf { it.eventId == id }
    }

    fun confirm(event: ClientEvent) = access {
        if (unconfirmed.remove(identity(event.userId, event.experimentKey), event.eventId)) commit()
    }

    fun populationExposure(user: String): ClientEvent? = access {
        population[user]?.let { mapper.readValue<ClientEvent>(it) }
    }

    private fun commit() {
        store.commit()
        store.sync()
    }

    fun append(event: ClientEvent): Boolean = access {
        val json = mapper.writeValueAsString(event)
        val position = ++sequence
        pending[position] = json
        when (event.type) {
            "exposure" -> {
                val key = identity(event.userId, event.experimentKey)
                unconfirmed.remove(key)
                exposures[key] = json
            }
            "population_exposure" -> population[event.userId] = json
        }
        commit()
        positions[event.eventId] = position
        true
    } ?: false

    fun acknowledge(results: List<EventResult>, queue: Map<String, ClientEvent>, dependents: List<String>): Boolean = access {
        val remove = mutableSetOf<String>()
        remove.addAll(dependents)
        for (result in results) {
            if (result.status == EventStatus.RETRY) continue
            remove.add(result.eventId)
            val event = queue[result.eventId] ?: continue
            if (event.type == "exposure" && result.status == EventStatus.QUEUED) {
                val key = identity(event.userId, event.experimentKey)
                val position = positions.getValue(event.eventId)
                // A newer variant may have replaced this exposure while HTTP was in flight.
                if (exposures[key] == pending[position]) unconfirmed[key] = event.eventId
            }
            if (result.status == EventStatus.REJECTED) {
                when (event.type) {
                    "exposure" -> forget(exposures, identity(event.userId, event.experimentKey), event.eventId)
                    "population_exposure" -> forget(population, event.userId, event.eventId)
                    else -> continue
                }
            }
        }
        if (remove.isEmpty()) return@access true
        for (id in remove) positions[id]?.let { pending.remove(it) }
        commit()
        for (id in remove) positions.remove(id)
        true
    } ?: false

    private fun forget(index: MVMap<String, String>, key: String, id: String) {
        val json = index[key] ?: return
        if (mapper.readValue<ClientEvent>(json).eventId == id) index.remove(key)
    }

    override fun close() {
        access { store.close() }
    }
}
