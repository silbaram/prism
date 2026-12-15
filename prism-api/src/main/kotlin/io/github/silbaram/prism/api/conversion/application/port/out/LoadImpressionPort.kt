package io.github.silbaram.prism.api.conversion.application.port.out

interface LoadImpressionPort {
    /** Resolve the referenced exposure, or the last recorded one when no ID is supplied. */
    fun loadConversionExposure(id: Long?, userId: String, experimentKey: String, eventName: String): ConversionExposure?
    fun loadLatestImpression(userId: String, experimentKey: String): Impression?
    fun loadLatestOccurredImpression(userId: String, experimentKey: String): Impression?
}

data class ConversionExposure(val id: Long, val variantName: String, val observationId: String?)

data class Impression(val id: Long, val variantName: String, val eventId: String?, val configVersion: String?,
                      val occurredAt: java.time.Instant)
