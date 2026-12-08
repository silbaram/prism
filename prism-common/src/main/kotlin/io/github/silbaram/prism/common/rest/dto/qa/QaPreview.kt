package io.github.silbaram.prism.common.rest.dto.qa

data class QaPreviewRequest(val userId: String, val experimentKey: String)

data class QaExposureReference(
    val id: String,
    val experimentKey: String,
    val userId: String,
    val assignmentId: Long,
    val assignmentVersion: Long,
    val variantId: Long
)

data class QaPreview(val variant: String, val settings: Map<String, Any>?, val exposure: QaExposureReference)

data class QaConversionRequest(val experimentKey: String, val exposureId: String, val eventName: String)
