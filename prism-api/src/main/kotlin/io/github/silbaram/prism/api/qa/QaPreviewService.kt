package io.github.silbaram.prism.api.qa

import io.github.silbaram.prism.common.rest.dto.qa.QaConversionRequest
import io.github.silbaram.prism.common.rest.dto.qa.QaExposureReference
import io.github.silbaram.prism.common.rest.dto.qa.QaPreview
import io.github.silbaram.prism.common.rest.dto.qa.QaPreviewRequest
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaAssignmentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaExposureEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaAssignmentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaExposureRepository
import jakarta.persistence.EntityManager
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

@Service
class QaPreviewService(
    private val experiments: ExperimentRepository,
    private val assignments: QaAssignmentRepository,
    private val exposures: QaExposureRepository,
    private val entityManager: EntityManager
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun preview(request: QaPreviewRequest): QaPreview {
        validateIdentity(request.experimentKey, request.userId)
        val experiment = eligibleExperiment(experiments.findByKey(request.experimentKey), request.experimentKey)
        val assignment = assignments.findByExperimentIdAndUserId(requireNotNull(experiment.id), request.userId)
            ?.takeIf { it.userId == request.userId && it.expiresAt > now() } ?: unavailable()
        val variant = experiment.variants.singleOrNull { it.name == assignment.variant } ?: unavailable()
        val settings = if (experiment.featureKey == null) null else try {
            FeatureSettings.readValues(requireNotNull(variant.settingsJson))
        } catch (_: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "QA variant settings are unavailable")
        }
        return QaPreview(variant.name, settings, QaExposureReference(UUID.randomUUID().toString(), experiment.key,
            assignment.userId, requireNotNull(assignment.id), requireNotNull(assignment.version), requireNotNull(variant.id)))
    }

    @Transactional
    fun recordExposure(reference: QaExposureReference) {
        validateIdentity(reference.experimentKey, reference.userId)
        validateExposureId(reference.id)
        val experiment = eligibleExperiment(experiments.findByKeyForUpdate(reference.experimentKey), reference.experimentKey)
        val time = now()
        val assignment = assignments.findByIdAndExperimentId(reference.assignmentId, requireNotNull(experiment.id))
            ?.takeIf { it.version == reference.assignmentVersion && it.userId == reference.userId && it.expiresAt > time }
            ?: unavailable()
        val variant = experiment.variants.singleOrNull { it.id == reference.variantId && it.name == assignment.variant } ?: unavailable()
        val previous = exposures.findById(reference.id).orElse(null)
        if (previous != null) {
            if (previous.assignment.id == assignment.id && previous.assignmentVersion == reference.assignmentVersion &&
                previous.variant.id == variant.id) return
            throw ResponseStatusException(HttpStatus.CONFLICT, "QA exposure ID already used")
        }
        entityManager.persist(QaExposureEntity(reference.id, assignment, reference.assignmentVersion, variant,
            experiment.goalEventName, time))
    }

    @Transactional
    fun recordConversion(request: QaConversionRequest) {
        validateIdentity(request.experimentKey, request.eventName)
        validateExposureId(request.exposureId)
        val experiment = eligibleExperiment(experiments.findByKeyForUpdate(request.experimentKey), request.experimentKey)
        val exposure = exposures.findById(request.exposureId).orElse(null) ?: unavailable()
        val time = now()
        val assignment = exposure.assignment
        if (assignment.experiment.id != experiment.id || assignment.version != exposure.assignmentVersion ||
            assignment.expiresAt <= time || assignment.variant != exposure.variant.name ||
            experiment.variants.none { it.id == exposure.variant.id }) unavailable()
        if (request.eventName != exposure.goalEventName || request.eventName != experiment.goalEventName) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "QA conversion must match the experiment goal")
        }
        if (exposure.convertedAt == null) exposure.convertedAt = time
    }

    private fun eligibleExperiment(experiment: ExperimentEntity?, key: String): ExperimentEntity =
        experiment?.takeIf { it.key == key && it.status in setOf(ExperimentStatus.DRAFT, ExperimentStatus.SCHEDULED) }
            ?: unavailable()

    private fun validateIdentity(key: String, value: String) {
        if (listOf(key, value).any { it.isBlank() || it.length > 255 }) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid QA identifiers")
        }
    }

    private fun validateExposureId(id: String) {
        val valid = id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        if (!valid) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid QA exposure ID")
    }

    private fun now(): LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)

    private fun unavailable(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, "QA preview is unavailable")
}
