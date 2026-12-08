package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaExposureEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

data class QaVariantEvidence(
    val variant: String,
    val lastExposureAt: LocalDateTime?,
    val lastConversionAt: LocalDateTime?,
    val lastConversionFromRecentExposureAt: LocalDateTime?
)

private const val RECENT_GOAL_CONVERSION = "x.goalEventName = :goal AND x.convertedAt BETWEEN :since AND :asOf"

interface QaExposureRepository : JpaRepository<QaExposureEntity, String> {
    @Query("""
        SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaVariantEvidence(
            v.name,
            MAX(CASE WHEN x.exposedAt >= :since THEN x.exposedAt ELSE NULL END),
            MAX(CASE WHEN $RECENT_GOAL_CONVERSION THEN x.convertedAt ELSE NULL END),
            MAX(CASE WHEN $RECENT_GOAL_CONVERSION AND x.exposedAt >= :since THEN x.convertedAt ELSE NULL END))
        FROM QaExposureEntity x JOIN x.assignment q JOIN x.variant v
        WHERE q.experiment.id = :experimentId AND v.experiment.id = :experimentId
          AND q.version = x.assignmentVersion AND q.expiresAt > :asOf
          AND v.name = q.variant AND v.weight > 0 AND x.exposedAt <= :asOf
          AND (x.exposedAt >= :since OR ($RECENT_GOAL_CONVERSION))
        GROUP BY v.name
    """)
    fun findCurrentEvidence(experimentId: Long, goal: String?, since: LocalDateTime, asOf: LocalDateTime): List<QaVariantEvidence>
}
