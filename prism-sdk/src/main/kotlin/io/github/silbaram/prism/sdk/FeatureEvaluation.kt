package io.github.silbaram.prism.sdk

import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import java.util.Collections

/** Values selected for rendering. Reading them does not record an exposure. */
class FeatureEvaluation internal constructor(
    values: Map<String, Any>,
    internal val assignment: AssignmentResponse?
) {
    val values: Map<String, Any> = Collections.unmodifiableMap(LinkedHashMap(values))
    val experimentKey: String? get() = assignment?.experimentKey
    val variant: String? get() = assignment?.variant
}
