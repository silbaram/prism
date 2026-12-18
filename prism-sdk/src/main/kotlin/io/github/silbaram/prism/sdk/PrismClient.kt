package io.github.silbaram.prism.sdk

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.common.rest.ResponseCode
import io.github.silbaram.prism.common.rest.dto.identity.ExperimentIdentity
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentRequest
import io.github.silbaram.prism.common.rest.dto.assign.validateSupportedVariants
import io.github.silbaram.prism.common.rest.dto.conversion.ConversionRequest
import io.github.silbaram.prism.common.rest.dto.conversion.ConversionResponse
import io.github.silbaram.prism.common.rest.dto.conversion.ExposureConversionRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import io.github.silbaram.prism.common.rest.dto.event.ExposureAnalysisContext
import io.github.silbaram.prism.common.rest.dto.event.PageViewContext
import io.github.silbaram.prism.common.rest.dto.qa.QaConversionRequest
import io.github.silbaram.prism.common.rest.dto.qa.QaPreview
import io.github.silbaram.prism.common.rest.dto.qa.QaPreviewRequest
import java.net.http.HttpResponse

/** Local evaluation by default. REMOTE persists assignments synchronously. Close on shutdown. */
class PrismClient @JvmOverloads constructor(
    private val baseUrl: String,
    private val timeout: Duration = Duration.ofSeconds(5),
    options: PrismClientOptions
) : AutoCloseable {
    /** Convenient authenticated construction for Java consumers. */
    @JvmOverloads
    constructor(baseUrl: String, apiKey: String, timeout: Duration = Duration.ofSeconds(5)) :
        this(baseUrl, timeout, PrismClientOptions(apiKey = apiKey))

    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()
    private val objectMapper = jacksonObjectMapper()
    private val assignmentReader = objectMapper.readerFor(AssignmentResponse::class.java)
        .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val apiKey = options.apiKey
    private val remoteClosed = AtomicBoolean()
    // A strategy registry remains fixed for this client. Multiple registries for one experiment
    // must all support its treatments, so restrictions can only become more conservative.
    private val supportedVariants = ConcurrentHashMap<String, Set<String>>()
    private val local = if (options.evaluationMode == EvaluationMode.LOCAL)
        LocalEvaluationClient(baseUrl.trimEnd('/'), timeout, options, client) else null

    /** Local: evaluate and enqueue exposure. Remote: synchronously persist exposure. */
    @JvmOverloads
    fun assign(userId: String, experimentKey: String, attributes: Map<String, Any> = emptyMap(), analysis: ExposureAnalysisContext? = null): AssignmentResponse {
        val available = supportedVariants[experimentKey]
        if (available?.isEmpty() == true) return errorResponse(userId, experimentKey, "No common supported variants")
        return local?.assign(userId, experimentKey, attributes, analysis, available)
            ?: if (attributes.isNotEmpty() || analysis != null) errorResponse(userId, experimentKey, "Attributes require local evaluation")
            else requestAssignment(userId, experimentKey, available)
    }

    /** Register all available strategy names without reallocating users into the supported subset. */
    fun assignSupported(userId: String, experimentKey: String, variants: Set<String>): AssignmentResponse = try {
        require(userId.isNotBlank() && userId.length <= 255 && experimentKey.isNotBlank() && experimentKey.length <= 255)
        val registered = try {
            variants.toSet().also(::validateSupportedVariants)
        } catch (exception: Exception) {
            // A rejected registry must not leave old exposures eligible for unrestricted
            // conversions, including the first registration of an empty/invalid registry.
            supportedVariants[experimentKey] = emptySet()
            throw exception
        }
        val available = requireNotNull(supportedVariants.compute(experimentKey) { _, previous ->
            previous?.intersect(registered) ?: registered
        })
        if (available.isEmpty()) errorResponse(userId, experimentKey, "No common supported variants")
        else assign(userId, experimentKey)
    } catch (exception: Exception) {
        if (exception is InterruptedException) Thread.currentThread().interrupt()
        errorResponse(userId, experimentKey, exception.javaClass.simpleName)
    }

    private fun requestAssignment(userId: String, experimentKey: String, available: Set<String>?): AssignmentResponse = try {
        val request = HttpRequest.newBuilder(URI.create("${baseUrl.trimEnd('/')}/v1/assign"))
            .timeout(timeout).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(
                AssignmentRequest(userId, experimentKey, available))))
        val response = sendWithTimeout(client, request, timeout, apiKey)
        readAssignment(response, userId, experimentKey, available)
    } catch (exception: Exception) {
        if (exception is InterruptedException) Thread.currentThread().interrupt()
        errorResponse(userId, experimentKey, exception.javaClass.simpleName)
    }

    private fun readAssignment(response: HttpResponse<String>, userId: String, experimentKey: String,
                               available: Set<String>?): AssignmentResponse {
        if (response.statusCode() != 200) return errorResponse(userId, experimentKey, "HTTP ${response.statusCode()}")
        val result = assignmentReader.readValue<AssignmentResponse>(response.body())
        if (result.userId != userId || result.experimentKey != experimentKey ||
            (available != null && result.variant != null && result.variant !in available)) {
            return errorResponse(userId, experimentKey, "Unsupported or mismatched assignment response")
        }
        if (result.resultCode == ResponseCode.SUCCESS.code && (result.variant.isNullOrBlank() ||
                (result.remoteImpressionId ?: 0) <= 0)) {
            return errorResponse(userId, experimentKey, "Missing variant or invalid impression ID")
        }
        return result
    }

    /** Pure local evaluation. Call recordExposure only when the experience is actually shown. */
    @JvmOverloads
    fun evaluate(userId: String, experimentKey: String, attributes: Map<String, Any> = emptyMap()): AssignmentResponse =
        local?.evaluate(userId, experimentKey, attributes, supportedVariants[experimentKey])
            ?: errorResponse(userId, experimentKey, "Pure evaluation requires local mode")

    @JvmOverloads
    fun recordExposure(assignment: AssignmentResponse, analysis: ExposureAnalysisContext? = null): Boolean {
        val evaluation = local ?: return false
        if (!supportsLocalExposure(assignment)) return false
        return evaluation.recordExposure(assignment, analysis)
    }
    /** Evaluate a stable feature key in LOCAL mode. Supply the service's default values for each field. */
    @JvmOverloads
    fun evaluateFeature(userId: String, featureKey: String, defaults: Map<String, Any>,
                        attributes: Map<String, Any> = emptyMap()): FeatureEvaluation =
        local?.evaluateFeature(userId, featureKey, defaults, attributes, supportedVariants::get) ?: FeatureEvaluation(defaults, null)

    /** Call after rendering. Keep the returned reference for trackConversion. */
    @JvmOverloads
    fun recordFeatureExposure(evaluation: FeatureEvaluation, analysis: ExposureAnalysisContext? = null): AssignmentResponse? {
        val assignment = evaluation.assignment ?: return null
        if (!supportsLocalExposure(assignment)) return null
        return local?.recordFeatureExposure(evaluation, analysis)
    }

    private fun supportsLocalExposure(assignment: AssignmentResponse, available: Set<String>? = supportedVariants[assignment.experimentKey]): Boolean {
        if (available == null) return true
        return assignment.variant in available && local?.supportsVariants(assignment.experimentKey, available) == true
    }

    /** Resolve the registered QA variant for a draft or scheduled experiment, without recording an exposure. */
    fun evaluateQa(userId: String, experimentKey: String): QaPreview? =
        postJson("qa/preview", QaPreviewRequest(userId, experimentKey)) { response ->
            if (response.statusCode() != 200) return@postJson null
            objectMapper.readValue<QaPreview>(response.body()).takeIf {
                it.exposure.userId == userId && it.exposure.experimentKey == experimentKey
            }
        }

    /** Record QA evidence after showing the previewed experience. Safe to retry with the same preview. */
    fun recordQaExposure(preview: QaPreview): Boolean =
        postJson("qa/exposures", preview.exposure) { it.statusCode() == 204 } ?: false

    /** Record the goal against this QA exposure after the tested action succeeds. */
    fun trackQaConversion(preview: QaPreview, eventName: String): Boolean =
        postJson("qa/conversions", QaConversionRequest(preview.exposure.experimentKey, preview.exposure.id, eventName)) {
            it.statusCode() == 204
        } ?: false

    /** Resolve once on login, including in LOCAL mode. Keep the result in the server session. */
    @JvmOverloads
    fun resolveIdentity(accountId: String, anonymousId: String? = null): IdentityResolution {
        require(ExperimentIdentity.validAccount(accountId)) { "Invalid account ID" }
        require(anonymousId == null || ExperimentIdentity.validAnonymous(anonymousId)) { "Invalid guest ID" }
        val body = buildMap {
            put("accountId", accountId)
            if (anonymousId != null) put("anonymousId", anonymousId)
        }
        return postJson("identities/resolve", body) { response ->
            when (response.statusCode()) {
                200 -> objectMapper.readTree(response.body())?.get("userId")?.textValue()
                    ?.takeIf { ExperimentIdentity.validResolution(it, anonymousId) }
                    ?.let { IdentityResolution.Resolved(it) }
                409 -> IdentityResolution.Conflict
                else -> null
            }
        } ?: IdentityResolution.Unavailable
    }

    private fun <T> postJson(path: String, payload: Any, read: (HttpResponse<String>) -> T): T? = try {
        val request = HttpRequest.newBuilder(URI.create("${baseUrl.trimEnd('/')}/v1/$path"))
            .timeout(timeout).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
        read(sendWithTimeout(client, request, timeout, apiKey))
    } catch (exception: Exception) {
        if (exception is InterruptedException) Thread.currentThread().interrupt()
        logger.warn("Prism request failed: operation={}, error={}", path, exception.javaClass.simpleName)
        null
    }

    fun refreshConfig(): Boolean = local?.refreshConfig() ?: false
    fun isInHoldout(userId: String): Boolean? = local?.isInHoldout(userId)
    fun recordPopulationExposure(userId: String): Boolean = local?.recordPopulationExposure(userId) ?: false
    fun trackPopulationConversion(userId: String, eventName: String): Boolean = local?.trackPopulationConversion(userId, eventName) ?: false
    fun flush(): Boolean = local?.flush() ?: true
    val pendingEventCount: Int get() = local?.pendingEventCount ?: 0
    /** Local diagnostics are an immutable observation, not a network request or server health guarantee. */
    val diagnostics: SdkDiagnostics get() = local?.diagnostics
        ?: SdkDiagnostics(EvaluationMode.REMOTE, remoteClosed.get(), null, null, null)
    /** Rejected targeting definitions by experiment key; excludes rule text and user attributes. */
    val targetingConfigurationErrors: Map<String, String> get() = local?.targetingConfigurationErrors ?: emptyMap()
    /** Lifetime user/experiment dedup entries, retained after acknowledgement; zero in REMOTE mode. */
    val exposureDedupCount: Int get() = local?.exposureDedupCount ?: 0
    /** Separately bounded population-user dedup entries; zero in REMOTE mode. */
    val populationExposureDedupCount: Int get() = local?.populationExposureDedupCount ?: 0
    /** Capacity-rejected registration attempts over this client's lifetime, including repeated attempts. */
    val exposureDedupRejectedCount: Long get() = local?.exposureDedupRejectedCount ?: 0
    val populationExposureDedupRejectedCount: Long get() = local?.populationExposureDedupRejectedCount ?: 0
    override fun close() {
        // In LOCAL mode the winning close/shutdown hook owns transport teardown after its final flush.
        if (local != null) local.close() else if (remoteClosed.compareAndSet(false, true)) client.shutdownNow()
    }

    /** Looks up a prior exposure without assigning or recording a new exposure. */
    @JvmOverloads
    fun getAssignment(userId: String, experimentKey: String, exposureCacheTtl: Duration = Duration.ofSeconds(30)): AssignmentResponse =
        local?.getAssignment(userId, experimentKey, exposureCacheTtl) ?: lookupAssignment(userId, experimentKey)

    private fun lookupAssignment(userId: String, experimentKey: String): AssignmentResponse {
        return try {
            val encodedUserId = URLEncoder.encode(userId, StandardCharsets.UTF_8)
            val encodedKey = URLEncoder.encode(experimentKey, StandardCharsets.UTF_8)
            val request = HttpRequest.newBuilder()
                .uri(URI.create("${baseUrl.trimEnd('/')}/v1/assignments?userId=$encodedUserId&experimentKey=$encodedKey&order=RECORDED"))
                .GET().timeout(timeout)
            val response = sendWithTimeout(client, request, timeout, apiKey)
            readAssignment(response, userId, experimentKey, supportedVariants[experimentKey])
        } catch (exception: Exception) {
            if (exception is InterruptedException) Thread.currentThread().interrupt()
            errorResponse(userId, experimentKey, exception.javaClass.simpleName)
        }
    }

    /** Local: true means queued against a prior local exposure. Remote: true means server accepted. */
    fun trackConversion(assignment: AssignmentResponse, eventName: String): Boolean {
        val available = supportedVariants[assignment.experimentKey]
        if (local != null) return supportsLocalExposure(assignment, available) && local.trackConversion(assignment, eventName, available)
        val variant = assignment.variant ?: return false
        val id = assignment.remoteImpressionId ?: return false
        if (id <= 0 || variant.isBlank() || assignment.resultCode != ResponseCode.SUCCESS.code ||
            (available != null && variant !in available)) return false
        val payload = ExposureConversionRequest(assignment.userId, assignment.experimentKey, eventName, id, variant, available)
        return sendConversion("conversions/exposure", payload, assignment.userId, assignment.experimentKey, eventName)
    }

    /** LOCAL only. Reuse the business event UUID and timestamp on retries, including refunds. */
    fun trackRevenue(assignment: AssignmentResponse, eventName: String, eventId: java.util.UUID,
                     revenue: io.github.silbaram.prism.common.rest.dto.event.Revenue, occurredAt: Instant): Boolean =
        supportsLocalTracking(assignment.experimentKey) && local?.trackRevenue(assignment, eventName, eventId,
            revenue, occurredAt, supportedVariants[assignment.experimentKey]) == true

    /** Queue a viewed route against an actual LOCAL experiment exposure. */
    @JvmOverloads
    fun trackPageView(assignment: AssignmentResponse, page: PageViewContext, occurredAt: Instant = Instant.now()): Boolean =
        supportsLocalTracking(assignment.experimentKey) &&
            (local?.trackPageView(assignment, page, occurredAt, supportedVariants[assignment.experimentKey]) ?: false)

    /** Tracks against the most recent known exposure, refreshing it after exposureCacheTtl. */
    @JvmOverloads
    fun trackConversion(userId: String, experimentKey: String, eventName: String,
                        exposureCacheTtl: Duration = Duration.ofSeconds(30)): Boolean {
        local?.let {
            if (!supportsLocalTracking(experimentKey)) return false
            return it.trackConversion(userId, experimentKey, eventName, exposureCacheTtl, supportedVariants[experimentKey])
        }
        val available = supportedVariants[experimentKey]
        if (available?.isEmpty() == true) return false
        val payload = ConversionRequest(experimentKey, userId, eventName, available)
        return sendConversion("conversions", payload, userId, experimentKey, eventName)
    }

    private fun sendConversion(path: String, payload: Any, userId: String, experimentKey: String, eventName: String): Boolean {
        return try {
            val request = HttpRequest.newBuilder()
                .uri(URI.create("${baseUrl.trimEnd('/')}/v1/$path"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .timeout(timeout)
            val response = sendWithTimeout(client, request, timeout, apiKey)
            val accepted = response.statusCode() == 200 &&
                objectMapper.readValue<ConversionResponse>(response.body()).resultCode == ResponseCode.SUCCESS.code
            if (!accepted) logger.warn("Conversion rejected: userId={}, experimentKey={}, eventName={}, HTTP={}",
                maskUserId(userId), experimentKey, eventName, response.statusCode())
            accepted
        } catch (exception: Exception) {
            if (exception is InterruptedException) Thread.currentThread().interrupt()
            logger.warn("Conversion failed: userId={}, experimentKey={}, error={}",
                maskUserId(userId), experimentKey, exception.javaClass.simpleName)
            false
        }
    }

    private fun supportsLocalTracking(experimentKey: String): Boolean = supportedVariants[experimentKey]?.let {
        local?.supportsVariants(experimentKey, it) == true
    } ?: true

    private fun errorResponse(userId: String, experimentKey: String, error: String): AssignmentResponse {
        logger.warn("Assignment request failed: userId={}, experimentKey={}, error={}", maskUserId(userId), experimentKey, error)
        return AssignmentResponse(userId, experimentKey, null, SdkResponseCode.CLIENT_ERROR.code, "Assignment failed: $error")
    }
}
