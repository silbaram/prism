package io.github.silbaram.prism.common.rest.dto.conversion

data class ConversionRequest(
    val experimentKey: String,
    val userId: String,
    val eventName: String,
    val supportedVariants: Set<String>? = null
)

/** Identifies the exact exposure selected by the caller. */
data class ExposureConversionRequest(
    val userId: String,
    val experimentKey: String,
    val eventName: String,
    val impressionId: Long,
    val variant: String,
    val supportedVariants: Set<String>? = null
)
