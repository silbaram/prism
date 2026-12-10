package io.github.silbaram.prism.api.conversion.application.port.out

interface LoadImpressionPort {
    fun loadImpression(id: Long, userId: String, experimentKey: String): Impression?
    fun loadLatestImpression(userId: String, experimentKey: String): Impression?
    fun loadLatestOccurredImpression(userId: String, experimentKey: String): Impression?
}

data class Impression(val id: Long, val variantName: String, val eventId: String?, val configVersion: String?,
                      val occurredAt: java.time.Instant)
