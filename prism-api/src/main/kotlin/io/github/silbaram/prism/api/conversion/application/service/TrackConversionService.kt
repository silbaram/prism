package io.github.silbaram.prism.api.conversion.application.service

import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionCommand
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionResult
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionUseCase
import io.github.silbaram.prism.api.conversion.application.port.out.LoadImpressionPort
import io.github.silbaram.prism.api.conversion.application.port.out.RecordConversionPort
import io.github.silbaram.prism.api.conversion.application.port.out.LoadConversionVariantsPort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Records events only for a previously exposed user, attributed to the requested exposure or the latest for identity-based calls. */
@Service
class TrackConversionService(
    private val loadImpressionPort: LoadImpressionPort,
    private val recordConversionPort: RecordConversionPort,
    private val loadConversionVariantsPort: LoadConversionVariantsPort
) : TrackConversionUseCase {
    @Transactional
    override fun trackConversion(command: TrackConversionCommand): TrackConversionResult {
        command.supportedVariants?.let { supported ->
            val variants = loadConversionVariantsPort.loadConversionVariants(command.experimentKey)
                ?: return TrackConversionResult.Rejected(command)
            if (variants.none { it.weight > 0 } || variants.any { it.weight > 0 && it.name !in supported })
                return TrackConversionResult.Rejected(command)
        }
        val reference = command.exposure
        val impression = if (reference == null) {
            loadImpressionPort.loadLatestImpression(command.userId, command.experimentKey)
        } else {
            loadImpressionPort.loadImpression(reference.impressionId, command.userId, command.experimentKey)
                ?.takeIf { it.variantName == reference.variant }
        }
        if (impression == null) return TrackConversionResult.Rejected(command)
        if (command.supportedVariants?.let { impression.variantName !in it } == true)
            return TrackConversionResult.Rejected(command)
        recordConversionPort.recordConversion(command.experimentKey, command.userId,
            command.eventName, impression)
        return TrackConversionResult.Recorded(command, impression.variantName)
    }
}
