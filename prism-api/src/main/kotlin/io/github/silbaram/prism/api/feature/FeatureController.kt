package io.github.silbaram.prism.api.feature

import io.github.silbaram.prism.api.pipeline.EventAdmission
import io.github.silbaram.prism.common.rest.dto.event.ClientEvent
import io.github.silbaram.prism.common.rest.dto.event.EventResult
import io.github.silbaram.prism.core.model.FeatureSettings
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

data class FeatureExposureRequest(val decision: FeatureDecision, val timestamp: String)
data class FeatureConversionRequest(val decision: FeatureDecision, val eventId: String, val eventName: String, val timestamp: String,
                                    val revenue: Map<String, Any?>? = null)

@RestController
@RequestMapping("/v1/features")
class FeatureController(private val evaluations: FeatureEvaluationService, private val events: EventAdmission) {
    @PostMapping("/evaluate")
    fun evaluate(@RequestBody request: FeatureRequest): ResponseEntity<FeatureResponse> {
        if (request.userId.isBlank() || request.userId.length > 255 || !FeatureSettings.validKey(request.featureKey))
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid userId or featureKey")
        if (!FeatureSettings.validDefaults(request.defaults))
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid feature defaults")
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(evaluations.evaluate(request))
    }

    @PostMapping("/exposures")
    fun expose(@RequestBody request: FeatureExposureRequest): EventResult = with(request.decision) {
        events.admit(listOf(ClientEvent(exposureEventId, "exposure", userId, experimentKey, variant,
            request.timestamp, configVersion))).results.single()
    }

    @PostMapping("/conversions")
    fun convert(@RequestBody request: FeatureConversionRequest): EventResult = with(request.decision) {
        events.admit(listOf(ClientEvent(request.eventId, "conversion", userId, experimentKey, variant,
            request.timestamp, configVersion, request.eventName, exposureEventId,
            extensions = request.revenue?.let { mapOf("revenue" to it) }.orEmpty()))).results.single()
    }
}
