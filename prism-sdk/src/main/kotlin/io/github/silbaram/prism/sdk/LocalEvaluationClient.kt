package io.github.silbaram.prism.sdk

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.benmanes.caffeine.cache.Caffeine
import io.github.silbaram.prism.common.rest.ResponseCode
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import io.github.silbaram.prism.common.rest.dto.config.ConfigResponse
import io.github.silbaram.prism.common.rest.dto.config.ExperimentConfig
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.common.rest.dto.event.*
import io.github.silbaram.prism.core.model.Experiment
import io.github.silbaram.prism.common.rest.dto.config.featureExperiments
import io.github.silbaram.prism.common.rest.dto.config.toExperiment
import io.github.silbaram.prism.core.model.validateExperimentIdentities
import io.github.silbaram.prism.core.splitter.TrafficSplitter
import io.github.silbaram.prism.core.targeting.UserContext
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.net.http.*
import java.time.Duration
import java.time.Instant
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import java.util.concurrent.locks.ReentrantLock

internal class LocalEvaluationClient(
    private val baseUrl: String,
    private val timeout: Duration,
    private val options: PrismClientOptions,
    private val http: HttpClient,
    private val clock: Clock = Clock.systemUTC(),
    private val ticker: () -> Long = System::nanoTime
) : AutoCloseable {
    private data class Snapshot(val version: String, val etag: String?, val experiments: Map<String, Experiment>,
                                val holdout: io.github.silbaram.prism.core.model.HoldoutPolicy, val revision: Long, val holdoutConfigured: Boolean,
                                val targetingErrors: Map<String, String>, val features: Map<String, ExperimentConfig>,
                                val featureExperimentKeys: Set<String>, val liveFeatures: Map<String, Map<String, Any>>,
                                val confirmedAt: Instant, val confirmedAtNanos: Long)
    private data class Key(val userId: String, val experimentKey: String)
    private data class CachedExposure(val event: ClientEvent, val cachedAt: Long = System.nanoTime())
    private data class CommittedExposure(val occurredAt: Instant, val event: ClientEvent?) {
        fun precedes(pending: ClientEvent): Boolean {
            val order = occurredAt.compareTo(Instant.parse(pending.timestamp))
            return order < 0 || (order == 0 && event?.eventId.orEmpty() < pending.eventId)
        }
    }
    private sealed interface ExposureAdmission {
        data class Recorded(val event: ClientEvent) : ExposureAdmission
        data object Unavailable : ExposureAdmission
        data object CapacityReached : ExposureAdmission
        data object StaleConfiguration : ExposureAdmission
    }
    private val mapper = jacksonObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val configReader = mapper.readerFor(ConfigResponse::class.java)
        .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val snapshot = AtomicReference<Snapshot?>()
    val targetingConfigurationErrors: Map<String, String> get() = snapshot.get()?.targetingErrors?.toMap() ?: emptyMap()
    private fun hasTargetingError(experimentKey: String) = snapshot.get()?.targetingErrors?.containsKey(experimentKey) == true
    private val initialized = CountDownLatch(1)
    private val closed = AtomicBoolean()
    private val shutdownCompleted = CountDownLatch(1)
    private val refreshLock = Any()
    private val fetchLock = Any()
    private val queue = LinkedHashMap<String, ClientEvent>()
    private val delivery = EventDeliveryMonitor(clock, ticker)
    // Config diagnostics use refreshLock; monotonic freshness belongs to the installed snapshot.
    private var configAttemptAt: Instant? = null
    private var configSyncResult = ConfigSyncResult.NOT_ATTEMPTED
    private var configFailureCount = 0L
    private var configFailureAt: Instant? = null
    private var configFailure: SdkDiagnosticFailure? = null
    private var configFailureHttpStatus: Int? = null
    private val staleRejectedCount = AtomicLong()
    private val exposures = Caffeine.newBuilder().maximumSize(options.exposureCacheMaximumSize).build<Key, CachedExposure>()
    // Pending exposures must survive cache expiry/eviction until the collector acknowledges them.
    private val pendingExposures = HashMap<Key, ClientEvent>()
    // With persistence these maps cache the latest receipts, with a disk lookup on misses.
    // Keep the original reference/version so conversions still point to an actual exposure.
    private val recordedExposures = LinkedHashMap<Key, ClientEvent>()
    // Only retain definitions used by registered strategies. They remain valid for conversions
    // after pause/end removes the experiment from the active snapshot (its design is locked).
    private val supportedDefinitions = ConcurrentHashMap<String, Experiment>()
    private val populationExposures = LinkedHashMap<String, ClientEvent>()
    private val exposureDedupDiagnostics = ExposureDedupDiagnostics { total, sinceLastWarning ->
        logger.warn("Exposure deduplication capacity reached; rejecting new user/experiment exposures: used={}, capacity={}, rejectedSinceLastWarning={}, rejectedTotal={}",
            recordedExposures.size, options.exposureDedupCapacity, sinceLastWarning, total)
    }
    private val populationDedupDiagnostics = ExposureDedupDiagnostics { total, sinceLastWarning ->
        logger.warn("Population exposure deduplication capacity reached; rejecting new users: used={}, capacity={}, rejectedSinceLastWarning={}, rejectedTotal={}",
            populationExposures.size, options.exposureDedupCapacity, sinceLastWarning, total)
    }
    private val rejectedExposures = Caffeine.newBuilder().maximumSize(options.eventQueueCapacity.toLong())
        .build<String, Boolean>()
    private val eventStore = options.eventStoreDirectory?.let { directory ->
        try {
            LocalEventStore.open(directory, baseUrl, mapper, options.eventQueueCapacity) { event ->
                queue[event.eventId] = event
                delivery.enqueued(event.eventId)
                if (event.type == "exposure") pendingExposures[Key(event.userId, event.experimentKey)] = event
            }
        } catch (error: NoClassDefFoundError) {
            throw IllegalStateException("Persistent event storage requires com.h2database:h2:2.4.240", error)
        }
    }
    private val restoredEventCount = queue.size
    private val flushLock = ReentrantLock()
    private val flushScheduled = AtomicBoolean()
    private fun scheduler(name: String) = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, name).apply { isDaemon = true }
    }
    private val configWorker = scheduler("prism-config-sync")
    private val eventWorker = scheduler("prism-event-flush")
    private val stream = if (options.configStreaming) ConfigStreamClient(baseUrl, timeout, options.apiKey, http, ::installStreamConfig) else null
    private val shutdownHook = Thread({ close() }, "prism-shutdown")

    init {
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        configWorker.scheduleWithFixedDelay({ refreshConfig() }, 0, options.configSyncInterval.toMillis(), TimeUnit.MILLISECONDS)
        eventWorker.scheduleWithFixedDelay({ flush() }, options.eventFlushInterval.toMillis(),
            options.eventFlushInterval.toMillis(), TimeUnit.MILLISECONDS)
    }

    fun refreshConfig(): Boolean = synchronized(fetchLock) {
        if (closed.get()) return false
        synchronized(refreshLock) { configAttemptAt = clock.instant() }
        try {
            val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/config")).timeout(timeout).GET()
            val requestedState = snapshot.get()
            requestedState?.etag?.let { request.header("If-None-Match", it) }
            val response = send(request)
            if (closed.get()) return false
            if (response.statusCode() == 304) return synchronized(refreshLock) {
                if (closed.get()) return false
                if (requestedState?.etag == null) throw DiagnosticException(SdkDiagnosticFailure.INVALID_RESPONSE)
                val current = snapshot.get() ?: throw DiagnosticException(SdkDiagnosticFailure.INVALID_RESPONSE)
                // An older conditional request cannot confirm a newer streamed revision.
                if (current.version == requestedState.version && current.revision == requestedState.revision) {
                    snapshot.set(current.copy(confirmedAt = clock.instant(), confirmedAtNanos = ticker()))
                    configSyncResult = ConfigSyncResult.SUCCESS
                    configFailureCount = 0
                }
                true
            }
            if (response.statusCode() != 200) throw DiagnosticException(SdkDiagnosticFailure.HTTP_ERROR, response.statusCode())
            installConfig(response.body(), response.headers().firstValue("ETag").orElse(null))
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            recordConfigFailure(e)
            logger.warn("Configuration sync failed; retaining last successful snapshot: {}", diagnosticFailure(e))
            false
        }
    }

    private fun installStreamConfig(body: String) {
        synchronized(refreshLock) { configAttemptAt = clock.instant() }
        try { installConfig(body, null) }
        catch (error: Exception) { recordConfigFailure(error) }
    }

    private fun recordConfigFailure(error: Exception) = synchronized(refreshLock) {
        if (!closed.get()) {
            configSyncResult = ConfigSyncResult.FAILED
            configFailureCount++
            configFailureAt = clock.instant()
            configFailure = diagnosticFailure(error)
            configFailureHttpStatus = diagnosticHttpStatus(error)
        }
    }

    private fun installConfig(body: String, etag: String?): Boolean = synchronized(refreshLock) {
        if (closed.get()) return false
        val config = configReader.readValue<ConfigResponse>(body)
        require(config.revision >= 0)
        if (config.revision < (snapshot.get()?.revision ?: 0)) throw DiagnosticException(SdkDiagnosticFailure.OUTDATED_REVISION)
        require(config.version.matches(Regex("[0-9a-f]{64}"))) { "Invalid configuration version" }
        require(config.experiments.map { it.key }.toSet().size == config.experiments.size) { "Duplicate experiment keys" }
        val holdout = io.github.silbaram.prism.core.model.HoldoutPolicy(config.holdout.key, config.holdout.basisPoints)
        require(config.holdout.configured || config.holdout.basisPoints == 0) { "An unconfigured holdout cannot exclude users" }
        snapshot.get()?.takeIf { it.holdoutConfigured }?.let {
            require(config.holdout.configured && it.holdout == holdout) { "A permanent holdout cannot change" }
        }
        val definitions = config.experiments.associate { definition ->
            require(definition.status == "ACTIVE") { "Invalid active experiment" }
            validateExperimentIdentities(definition.key, definition.variants.map { it.name })
            definition.key to definition.toExperiment(holdout)
        }
        val targetingErrors = definitions.values.mapNotNull { experiment ->
            try {
                experiment.targetingRules.forEach { rule ->
                    require(rule.condition.isNotBlank()) { "Targeting rule cannot be blank" }
                    options.targetingEvaluator.validateSyntax(rule.condition)
                }
                null
            } catch (exception: IllegalArgumentException) {
                logger.warn("Targeting configuration rejected: experimentKey={}, reason={}", experiment.key, exception.javaClass.simpleName)
                experiment.key to exception.javaClass.simpleName
            }
        }.toMap()
        // Replace only after the entire response validates, including an empty active set.
        definitions.values.filter { it.layer != null }.groupBy { it.layer!!.key }.values.forEach { layer ->
            val ranges = layer.map { it.layer!! }.sortedBy { it.start }
            require(ranges.zipWithNext().all { (left, right) -> left.end <= right.start }) { "Overlapping layer allocations" }
        }
        supportedDefinitions.replaceAll { key, previous -> definitions[key] ?: previous }
        val features = config.featureExperiments()
        val featureExperimentKeys = config.experiments.filter { it.featureKey != null }.mapTo(mutableSetOf()) { it.key }
        snapshot.set(Snapshot(config.version, etag, definitions, holdout, config.revision, config.holdout.configured,
            targetingErrors, features, featureExperimentKeys, config.liveFeatures, clock.instant(), ticker()))
        configSyncResult = ConfigSyncResult.SUCCESS
        configFailureCount = 0
        initialized.countDown()
        true
    }

    /** Pure evaluation; does not send or enqueue an exposure. */
    fun evaluate(userId: String, experimentKey: String, attributes: Map<String, Any>, supportedVariants: Set<String>? = null): AssignmentResponse {
        if (closed.get() || !validIdentity(userId) || !validIdentity(experimentKey)) return failed(userId, experimentKey)
        val state = awaitSnapshot() ?: return failed(userId, experimentKey)
        return evaluate(userId, experimentKey, attributes, supportedVariants, state, viaFeatureKey = false)
    }

    private fun awaitSnapshot(): Snapshot? {
        if (snapshot.get() == null) {
            try { initialized.await(options.initializationTimeout.toMillis(), TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
        }
        return snapshot.get()?.takeUnless { closed.get() }
    }

    private fun evaluate(userId: String, experimentKey: String, attributes: Map<String, Any>,
                         supportedVariants: Set<String>?, state: Snapshot, viaFeatureKey: Boolean): AssignmentResponse {
        if (rejectStale(state)) return failed(userId, experimentKey, SdkResponseCode.STALE_CONFIGURATION)
        if (experimentKey in state.targetingErrors)
            return failed(userId, experimentKey, SdkResponseCode.TARGETING_CONFIGURATION_REJECTED)
        val experiment = state.experiments[experimentKey]
        if (supportedVariants != null && experiment != null) {
            supportedDefinitions.putIfAbsent(experimentKey, experiment)
            if (experiment.variants.any { it.weight > 0 && it.name !in supportedVariants })
                return AssignmentResponse(userId, experimentKey, null, SdkResponseCode.CLIENT_ERROR.code, "Experiment variants are not supported")
        }
        if (!viaFeatureKey && experimentKey in state.featureExperimentKeys) return failed(userId, experimentKey)
        val variant = try { experiment?.let {
            val proposed = TrafficSplitter.assign(it, userId, UserContext(attributes), targetingEvaluator = options.targetingEvaluator) ?: return@let null
            if (!it.stickyBucketing) proposed else {
                val stored = options.stickyAssignmentStore.getOrPut(userId, experimentKey, proposed.name)
                it.variants.firstOrNull { candidate -> candidate.name == stored }
            }
        } }
            catch (_: Exception) { return failed(userId, experimentKey) }
        if (variant != null && supportedVariants != null && variant.name !in supportedVariants)
            return failed(userId, experimentKey)
        val code = if (variant == null) ResponseCode.EXPERIMENT_NOT_FOUND else ResponseCode.SUCCESS
        return AssignmentResponse(userId, experimentKey, variant?.name, code.code, code.message, state.version)
    }

    fun evaluateFeature(userId: String, featureKey: String, defaults: Map<String, Any>,
                        attributes: Map<String, Any>, supportedVariants: (String) -> Set<String>?): FeatureEvaluation {
        if (closed.get() || !validIdentity(userId) || !FeatureSettings.validKey(featureKey)) return FeatureEvaluation(defaults, null)
        val state = awaitSnapshot() ?: return FeatureEvaluation(defaults, null)
        fun baseline(): FeatureEvaluation {
            val live = state.liveFeatures[featureKey]?.takeIf { FeatureSettings.compatible(it, defaults) }
            return FeatureEvaluation(live ?: defaults, null)
        }
        val definition = state.features[featureKey]
            ?: return if (rejectStale(state)) FeatureEvaluation(defaults, null) else baseline()
        val assignment = evaluate(userId, definition.key, attributes, supportedVariants(definition.key), state, viaFeatureKey = true)
        if (assignment.resultCode == SdkResponseCode.STALE_CONFIGURATION.code) return FeatureEvaluation(defaults, null)
        val settings = definition.variants.firstOrNull { it.name == assignment.variant }?.settings ?: return baseline()
        if (!FeatureSettings.compatible(settings, defaults)) return baseline()
        return FeatureEvaluation(settings, assignment)
    }

    fun recordFeatureExposure(evaluation: FeatureEvaluation, analysis: ExposureAnalysisContext?): AssignmentResponse? {
        val assignment = evaluation.assignment ?: return null
        if (snapshot.get()?.featureExperimentKeys?.contains(assignment.experimentKey) != true) return null
        val recorded = enqueueExposure(assignment, analysis) as? ExposureAdmission.Recorded ?: return null
        return assignment.copy(configVersion = recorded.event.configVersion, exposureEventId = recorded.event.eventId,
                exposureOccurredAt = recorded.event.timestamp)
    }

    fun assign(userId: String, experimentKey: String, attributes: Map<String, Any>, analysis: ExposureAnalysisContext? = null,
               supportedVariants: Set<String>? = null): AssignmentResponse {
        val result = evaluate(userId, experimentKey, attributes, supportedVariants)
        if (result.variant == null) return result
        return when (val admission = enqueueExposure(result, analysis)) {
            is ExposureAdmission.Recorded -> result.copy(configVersion = admission.event.configVersion, exposureEventId = admission.event.eventId,
                exposureOccurredAt = admission.event.timestamp)
            ExposureAdmission.CapacityReached -> failed(userId, experimentKey, SdkResponseCode.EXPOSURE_DEDUP_CAPACITY_REACHED)
            ExposureAdmission.Unavailable -> failed(userId, experimentKey)
            ExposureAdmission.StaleConfiguration -> failed(userId, experimentKey, SdkResponseCode.STALE_CONFIGURATION)
        }
    }

    fun recordExposure(result: AssignmentResponse, analysis: ExposureAnalysisContext? = null): Boolean = enqueueExposure(result, analysis) is ExposureAdmission.Recorded

    fun supportsVariants(experimentKey: String, supported: Set<String>): Boolean = synchronized(refreshLock) {
        val experiment = snapshot.get()?.experiments?.get(experimentKey) ?: supportedDefinitions[experimentKey] ?: return false
        experiment.variants.any { it.weight > 0 } && experiment.variants.none { it.weight > 0 && it.name !in supported }
    }

    /** null means no validated configuration is available; never guess the comparison cohort. */
    fun isInHoldout(userId: String): Boolean? = if (closed.get() || !validIdentity(userId)) null else
        snapshot.get()?.takeIf { it.holdoutConfigured && !blocksNewAssignments(it) }?.holdout?.excludes(userId)

    fun recordPopulationExposure(userId: String): Boolean {
        if (closed.get() || !validIdentity(userId)) return false
        if (snapshot.get() == null) try { initialized.await(options.initializationTimeout.toMillis(), TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        val state = snapshot.get()?.takeIf { it.holdoutConfigured } ?: return false
        synchronized(queue) {
            if (closed.get()) return false
            if (rejectStale(snapshot.get())) return false
            if (populationExposures.containsKey(userId) || eventStore?.populationExposure(userId) != null) return true
            if (eventStore == null && populationExposures.size >= options.exposureDedupCapacity) {
                populationDedupDiagnostics.reject()
                return false
            }
            val event = ClientEvent(UUID.randomUUID().toString(), "population_exposure", userId, state.holdout.key,
                if (state.holdout.excludes(userId)) "HOLDOUT" else "ELIGIBLE", Instant.now().toString(), state.version)
            if (!enqueue(event)) return false
            remember(populationExposures, userId, event)
        }
        scheduleFlush()
        return true
    }

    fun trackPopulationConversion(userId: String, eventName: String): Boolean {
        if (!validIdentity(eventName)) return false
        val queued = synchronized(queue) {
            if (closed.get()) return false
            val exposure = populationExposures[userId] ?: eventStore?.populationExposure(userId) ?: return false
            enqueueConversion(exposure, eventName, "population_conversion")
        }
        if (queued) scheduleFlush()
        return queued
    }

    private fun <K> remember(index: LinkedHashMap<K, ClientEvent>, key: K, event: ClientEvent) {
        index[key] = event
        if (index.size > options.exposureDedupCapacity) index.pollFirstEntry()
    }

    private fun enqueueExposure(result: AssignmentResponse, analysis: ExposureAnalysisContext? = null): ExposureAdmission {
        if (hasTargetingError(result.experimentKey)) return ExposureAdmission.Unavailable
        try { analysis?.validate() } catch (_: IllegalArgumentException) { return ExposureAdmission.Unavailable }
        val variant = result.variant ?: return ExposureAdmission.Unavailable
        val version = result.configVersion ?: return ExposureAdmission.Unavailable
        if (result.resultCode != ResponseCode.SUCCESS.code || !version.matches(Regex("[0-9a-f]{64}")) ||
            !validIdentity(result.userId) || !validIdentity(result.experimentKey) || !validIdentity(variant)) return ExposureAdmission.Unavailable
        val event = ClientEvent(UUID.randomUUID().toString(), "exposure", result.userId, result.experimentKey,
            variant, clock.instant().truncatedTo(ChronoUnit.MICROS).toString(), version, analysis = analysis?.copy(segments = analysis.segments.toMap()))
        synchronized(queue) {
            if (closed.get()) return ExposureAdmission.Unavailable
            if (rejectStale(snapshot.get())) return ExposureAdmission.StaleConfiguration
            val key = Key(result.userId, result.experimentKey)
            val previous = recordedExposures[key] ?: eventStore?.exposure(result.userId, result.experimentKey)
            previous?.takeIf { it.variant == variant }?.let {
                exposures.put(key, CachedExposure(it))
                return ExposureAdmission.Recorded(it)
            }
            if (eventStore == null && previous == null && recordedExposures.size >= options.exposureDedupCapacity) {
                exposureDedupDiagnostics.reject()
                return ExposureAdmission.CapacityReached
            }
            // A changed variant must remain observable as contamination; never attribute it to the old variant.
            if (!enqueue(event)) return ExposureAdmission.Unavailable
            remember(recordedExposures, key, event)
            exposures.put(key, CachedExposure(event))
            pendingExposures[key] = event
        }
        scheduleFlush()
        return ExposureAdmission.Recorded(event)
    }

    fun getAssignment(userId: String, experimentKey: String, cacheTtl: Duration): AssignmentResponse {
        val exposure = withExposure(userId, experimentKey, cacheTtl) { it }
        return if (exposure == null) AssignmentResponse(userId, experimentKey, null,
            ResponseCode.IMPRESSION_NOT_FOUND.code, ResponseCode.IMPRESSION_NOT_FOUND.message)
        else AssignmentResponse(userId, experimentKey, exposure.variant, ResponseCode.SUCCESS.code,
            ResponseCode.SUCCESS.message, exposure.configVersion, exposure.eventId, exposureOccurredAt = exposure.timestamp)
    }

    /** Resolve and consume under one monitor; cache admission/eviction must not change the result. */
    private fun <T> withExposure(userId: String, experimentKey: String, cacheTtl: Duration, consume: (ClientEvent) -> T): T? {
        require(!cacheTtl.isNegative) { "Exposure cache TTL must not be negative" }
        if (closed.get()) return null
        val key = Key(userId, experimentKey)
        val before = synchronized(queue) {
            pendingExposures[key]?.takeIf { it.eventId in queue }?.let { return consume(it) }
            exposures.getIfPresent(key)?.also {
                if (Duration.ofNanos(System.nanoTime() - it.cachedAt) < cacheTtl) return consume(it.event)
            }
        }
        // HTTP runs outside both the queue monitor and the cache's per-key lock.
        val lookedUp = lookupExposure(userId, experimentKey)
        return synchronized(queue) {
            if (closed.get()) return null
            pendingExposures[key]?.takeIf { it.eventId in queue }?.let { return consume(it) }
            val current = exposures.getIfPresent(key)
            // An assignment/lookup completed while HTTP was in flight: keep its newer reference.
            if (current != null && current !== before) return consume(current.event)
            val pending = pendingExposures[key] ?: eventStore?.queuedExposure(userId, experimentKey)
            // A QUEUED exposure may not have reached the database yet. Follow its occurrence
            // order (including the event ID tie-break) until the server has caught up.
            val resolved = when {
                pending == null -> lookedUp?.event
                lookedUp == null || lookedUp.precedes(pending) -> pending
                else -> {
                    pendingExposures.remove(key)
                    eventStore?.confirm(pending)
                    lookedUp.event
                }
            }
            if (resolved == null) {
                if (lookedUp != null) exposures.invalidate(key)
                return null
            }
            exposures.put(key, CachedExposure(resolved))
            consume(resolved)
        }
    }

    private fun lookupExposure(userId: String, experimentKey: String): CommittedExposure? {
        if (!validIdentity(userId) || !validIdentity(experimentKey) || closed.get()) return null
        return try {
            val user = URLEncoder.encode(userId, StandardCharsets.UTF_8)
            val key = URLEncoder.encode(experimentKey, StandardCharsets.UTF_8)
            val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/assignments?userId=$user&experimentKey=$key&order=OCCURRED_AT"))
                .timeout(timeout).GET()
            val response = send(request)
            if (response.statusCode() != 200 || closed.get()) return null
            val result = mapper.readValue<AssignmentResponse>(response.body())
            if (result.userId != userId || result.experimentKey != experimentKey ||
                result.resultCode != ResponseCode.SUCCESS.code) return null
            val timestamp = result.exposureOccurredAt ?: return null
            val occurredAt = Instant.parse(timestamp)
            if (!isValidEventTime(occurredAt)) return null
            // A synchronous REMOTE impression has no LOCAL event reference. Its timestamp
            // still matters: a newer REMOTE exposure supersedes a pending LOCAL conversion target.
            val id = result.exposureEventId ?: return CommittedExposure(occurredAt, null)
            val version = result.configVersion ?: return null
            val variant = result.variant ?: return null
            if (!canonicalUuid(id) || !version.matches(Regex("[0-9a-f]{64}")) || !validIdentity(variant)) return null
            CommittedExposure(occurredAt, ClientEvent(id, "exposure", userId, experimentKey, variant, timestamp, version))
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            logger.warn("Exposure lookup failed: {}", e.javaClass.simpleName)
            null
        }
    }

    /** true means queued locally. Server acknowledgement is reported by flush(). */
    fun trackConversion(userId: String, experimentKey: String, eventName: String, cacheTtl: Duration,
                        supportedVariants: Set<String>? = null): Boolean {
        if (hasTargetingError(experimentKey)) return false
        if (!validIdentity(eventName)) return false
        val queued = withExposure(userId, experimentKey, cacheTtl) { exposure ->
            if (supportedVariants != null && exposure.variant !in supportedVariants) false
            else enqueueConversion(exposure, eventName)
        } ?: false
        if (queued) scheduleFlush()
        return queued
    }

    /** An explicit reference can cross process boundaries even before the exposure batch arrives. */
    fun trackConversion(assignment: AssignmentResponse, eventName: String, supportedVariants: Set<String>? = null): Boolean {
        if (!validIdentity(eventName)) return false
        val exposure = explicitExposure(assignment, supportedVariants) ?: return false
        val queued = synchronized(queue) { enqueueConversion(exposure, eventName) }
        if (queued) scheduleFlush()
        return queued
    }

    fun trackRevenue(assignment: AssignmentResponse, eventName: String, eventId: UUID,
                     revenue: Revenue, occurredAt: Instant, supportedVariants: Set<String>?): Boolean {
        if (!isValidEventTime(occurredAt) || !validIdentity(eventName)) return false
        val exposure = explicitExposure(assignment, supportedVariants) ?: return false
        val id = eventId.toString()
        if (id == exposure.eventId || revenue.purchaseEventId == id || revenue.purchaseEventId == exposure.eventId) return false
        try { revenue.validate() } catch (_: IllegalArgumentException) { return false }
        val event = ClientEvent(id, "conversion", exposure.userId, exposure.experimentKey, exposure.variant,
            occurredAt.toString(), exposure.configVersion, eventName, exposure.eventId,
            extensions = mapOf(Revenue.FIELD to revenue.metadata()))
        val queued = synchronized(queue) {
            if (closed.get() || rejectedExposures.getIfPresent(exposure.eventId) == true) return false
            queue[id]?.let { pending ->
                // JSON restoration may narrow an amount from Long to Int.
                return pending.copy(extensions = event.extensions) == event && Revenue.parse(pending) == revenue
            }
            enqueue(event)
        }
        if (queued) scheduleFlush()
        return queued
    }

    fun trackPageView(assignment: AssignmentResponse, page: PageViewContext, occurredAt: Instant, supportedVariants: Set<String>?): Boolean {
        if (!isValidEventTime(occurredAt)) return false
        val exposure = explicitExposure(assignment, supportedVariants) ?: return false
        try { page.validate() } catch (_: IllegalArgumentException) { return false }
        val event = ClientEvent(UUID.randomUUID().toString(), PAGE_VIEW_EVENT, exposure.userId, exposure.experimentKey,
            exposure.variant, occurredAt.toString(), exposure.configVersion, exposureEventId = exposure.eventId,
            extensions = mapOf(PAGE_VIEW_CONTEXT to page.metadata()))
        val queued = synchronized(queue) {
            rejectedExposures.getIfPresent(exposure.eventId) != true && enqueue(event)
        }
        if (queued) scheduleFlush()
        return queued
    }

    private fun explicitExposure(assignment: AssignmentResponse, supportedVariants: Set<String>?): ClientEvent? {
        if (hasTargetingError(assignment.experimentKey)) return null
        val id = assignment.exposureEventId ?: return null
        val version = assignment.configVersion ?: return null
        val variant = assignment.variant ?: return null
        if (supportedVariants != null && variant !in supportedVariants) return null
        if (assignment.resultCode != ResponseCode.SUCCESS.code ||
            !listOf(assignment.userId, assignment.experimentKey, variant).all(::validIdentity) ||
            !version.matches(Regex("[0-9a-f]{64}")) || !canonicalUuid(id)) return null
        return ClientEvent(id, "exposure", assignment.userId, assignment.experimentKey, variant, Instant.now().toString(), version)
    }

    private fun enqueueConversion(exposure: ClientEvent, eventName: String, type: String = "conversion"): Boolean {
        if (rejectedExposures.getIfPresent(exposure.eventId) == true) return false
        return enqueue(ClientEvent(UUID.randomUUID().toString(), type, exposure.userId, exposure.experimentKey,
            exposure.variant, Instant.now().toString(), exposure.configVersion, eventName, exposure.eventId))
    }

    private fun canonicalUuid(id: String) = try { UUID.fromString(id).toString() == id } catch (_: IllegalArgumentException) { false }

    // Local exposure registration and event enqueueing use the same monitor.
    private fun enqueue(event: ClientEvent): Boolean {
        if (closed.get()) return false
        if (queue.size >= options.eventQueueCapacity) { delivery.capacityRejected++; return false }
        if (eventStore?.append(event) == false) return false
        queue[event.eventId] = event
        delivery.enqueued(event.eventId)
        return true
    }

    private fun age(state: Snapshot): Duration = Duration.ofNanos((ticker() - state.confirmedAtNanos).coerceAtLeast(0))
    private fun isStale(state: Snapshot): Boolean = options.maxConfigAge?.let { age(state) >= it } ?: false
    private fun blocksNewAssignments(state: Snapshot): Boolean =
        options.staleConfigPolicy == StaleConfigPolicy.BLOCK_NEW_ASSIGNMENTS && isStale(state)
    private fun rejectStale(state: Snapshot?): Boolean = (state != null && blocksNewAssignments(state)).also {
        if (it) staleRejectedCount.incrementAndGet()
    }

    val diagnostics: SdkDiagnostics get() {
        val configuration = synchronized(refreshLock) {
            val state = snapshot.get()
            ConfigurationDiagnostics(
                when {
                    state == null -> ConfigurationStatus.NOT_INITIALIZED
                    options.maxConfigAge == null -> ConfigurationStatus.UNBOUNDED
                    isStale(state) -> ConfigurationStatus.STALE
                    else -> ConfigurationStatus.FRESH
                },
                state?.version, state?.revision, state?.let(::age), options.maxConfigAge, options.staleConfigPolicy,
                configAttemptAt, state?.confirmedAt, configSyncResult, configFailureCount, configFailureAt, configFailure, configFailureHttpStatus,
                state?.targetingErrors?.size ?: 0, staleRejectedCount.get())
        }
        return synchronized(queue) {
            SdkDiagnostics(EvaluationMode.LOCAL, closed.get(), configuration, delivery.snapshot(queue.size, options.eventQueueCapacity),
                ExposureDedupSnapshot(recordedExposures.size, populationExposures.size, options.exposureDedupCapacity,
                    exposureDedupDiagnostics.rejectedCount, populationDedupDiagnostics.rejectedCount),
                eventStoreFailed = eventStore?.failed == true, persistentEvents = eventStore != null,
                restoredEventCount = restoredEventCount)
        }
    }

    val pendingEventCount: Int get() = synchronized(queue) { queue.size }
    val exposureDedupCount: Int get() = synchronized(queue) { recordedExposures.size }
    val populationExposureDedupCount: Int get() = synchronized(queue) { populationExposures.size }
    val exposureDedupRejectedCount: Long get() = exposureDedupDiagnostics.rejectedCount
    val populationExposureDedupRejectedCount: Long get() = populationDedupDiagnostics.rejectedCount

    private fun scheduleFlush() {
        if (pendingEventCount < options.eventBatchSize || !flushScheduled.compareAndSet(false, true)) return
        try { eventWorker.execute { try { flush() } finally { flushScheduled.set(false) } } }
        catch (_: RejectedExecutionException) { flushScheduled.set(false) }
    }

    /** Drains at most the events present at entry, within a total deadline. Failed batches retain IDs. */
    fun flush(): Boolean = flush(options.flushTimeout)

    private fun flush(totalBudget: Duration): Boolean {
        val deadline = System.nanoTime() + totalBudget.toNanos()
        try {
            if (!flushLock.tryLock(totalBudget.toNanos(), TimeUnit.NANOSECONDS)) return false
        } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        var batchInFlight = false
        try {
            val remaining = synchronized(queue) {
                if (eventStore?.failed == true) return false
                queue.keys.toList()
            }
            var rejected = false
            for (ids in remaining.chunked(options.eventBatchSize)) {
                val budget = deadline - System.nanoTime()
                if (budget <= 0) return false
                val batch = synchronized(queue) { ids.mapNotNull(queue::get) }
                if (batch.isEmpty()) continue
                val request = HttpRequest.newBuilder(URI.create("$baseUrl/v1/events"))
                    .timeout(Duration.ofNanos(minOf(timeout.toNanos(), budget)))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(EventsRequest(batch))))
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return false
                synchronized(queue) { delivery.beginBatch() }
                batchInFlight = true
                val response = send(request, Duration.ofNanos(minOf(timeout.toNanos(), remainingNanos)))
                if (response.statusCode() != 200) throw DiagnosticException(SdkDiagnosticFailure.HTTP_ERROR, response.statusCode())
                val results = mapper.readValue<EventsResponse>(response.body()).results
                if (results.size != batch.size || results.map { it.eventId }.toSet() != batch.map { it.eventId }.toSet())
                    throw DiagnosticException(SdkDiagnosticFailure.INVALID_RESPONSE)
                synchronized(queue) {
                    val refused = results.filter { it.status == EventStatus.REJECTED }.mapTo(hashSetOf()) { it.eventId }
                    val dependents = if (refused.isEmpty()) emptyList() else queue.values.filter { event ->
                        event.exposureEventId in refused ||
                            (event.extensions[Revenue.FIELD] as? Map<*, *>)?.get("purchaseEventId") in refused
                    }.map { it.eventId }
                    if (eventStore?.acknowledge(results, queue, dependents) == false)
                        throw DiagnosticException(SdkDiagnosticFailure.EVENT_STORE_ERROR)
                    delivery.acknowledgedBatch()
                    batchInFlight = false
                    results.forEach { result ->
                        delivery.acknowledged(result.eventId, result.status)
                        if (result.status != EventStatus.RETRY) {
                            val removed = queue.remove(result.eventId)
                            if (removed?.type == "exposure" && (eventStore != null || result.status != EventStatus.QUEUED)) {
                                pendingExposures.remove(Key(removed.userId, removed.experimentKey), removed)
                            }
                            if (result.status == EventStatus.REJECTED) {
                                rejected = true
                                logger.warn("Event rejected: id={}, reason={}", result.eventId, result.message)
                                if (removed?.type == "population_exposure") {
                                    rejectedExposures.put(removed.eventId, true)
                                    populationExposures.remove(removed.userId, removed)
                                }
                                if (removed?.type == "exposure") {
                                    rejectedExposures.put(removed.eventId, true)
                                    val key = Key(removed.userId, removed.experimentKey)
                                    recordedExposures.remove(key, removed)
                                    exposures.getIfPresent(key)?.takeIf { it.event.eventId == removed.eventId }
                                        ?.let { exposures.asMap().remove(key, it) }
                                }
                            }
                        }
                    }
                    for (id in dependents) {
                        if (queue.remove(id) != null) delivery.discarded(id)
                    }
                }
                // RETRY applies to these IDs only; later independent batches can still commit.
            }
            return !rejected && pendingEventCount == 0
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            if (batchInFlight) synchronized(queue) { delivery.failedBatch(e) }
            logger.warn("Event delivery failed; retaining queued events: {}", diagnosticFailure(e))
            return false
        } finally { flushLock.unlock() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            // A JVM hook must wait if an application thread already owns the final delivery.
            try { shutdownCompleted.await(options.shutdownTimeout.toNanos(), TimeUnit.NANOSECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            return
        }
        try {
            initialized.countDown()
            stream?.close()
            configWorker.shutdownNow()
            eventWorker.shutdown() // Allow an in-flight delivery to complete within flush's total deadline.
            if (!flush(options.shutdownTimeout)) logger.warn("Client closed with {} undelivered events", pendingEventCount)
        } finally {
            try {
                eventWorker.shutdownNow()
                http.shutdownNow()
                synchronized(queue) {
                    recordedExposures.clear()
                    populationExposures.clear()
                    eventStore?.close()
                }
                try { Runtime.getRuntime().removeShutdownHook(shutdownHook) } catch (_: IllegalStateException) { /* JVM shutdown */ }
            } finally { shutdownCompleted.countDown() }
        }
    }

    /** Bound the entire response body, including a peer that sends headers but never finishes its body. */
    private fun send(request: HttpRequest.Builder, budget: Duration = timeout) = sendWithTimeout(http, request, budget, options.apiKey)

    private fun validIdentity(value: String) = value.isNotBlank() && value.length <= 255
    private fun failed(userId: String, experimentKey: String, code: SdkResponseCode = SdkResponseCode.CLIENT_ERROR) =
        AssignmentResponse(userId, experimentKey, null, code.code,
            when (code) {
                SdkResponseCode.EXPOSURE_DEDUP_CAPACITY_REACHED -> "Exposure deduplication capacity reached"
                SdkResponseCode.TARGETING_CONFIGURATION_REJECTED -> "Targeting configuration unavailable or invalid"
                SdkResponseCode.STALE_CONFIGURATION -> "Configuration maximum age exceeded"
                else -> "Local evaluation unavailable"
            })
}
