package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaAssignmentEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

data class QaVariantAssignmentCount(val variant: String, val total: Long)

interface QaAssignmentRepository : JpaRepository<QaAssignmentEntity, Long> {
    @Query("""
        SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaVariantAssignmentCount(q.variant, COUNT(q))
        FROM QaAssignmentEntity q
        WHERE q.experiment.id = :experimentId AND q.expiresAt > :asOf AND q.variant IN :variants
        GROUP BY q.variant
    """)
    fun countActiveByVariant(experimentId: Long, asOf: LocalDateTime, variants: Collection<String>): List<QaVariantAssignmentCount>

    // In-flight references and past QA evidence carry the assignment version.
    @Modifying
    @Query("UPDATE QaAssignmentEntity q SET q.version = q.version + 1 WHERE q.experiment.id = :experimentId")
    fun invalidateEvidence(experimentId: Long): Int

    fun findByIdAndExperimentId(id: Long, experimentId: Long): QaAssignmentEntity?
    fun findByExperimentIdAndUserId(experimentId: Long, userId: String): QaAssignmentEntity?
    fun findByExperimentIdAndIdGreaterThanOrderByIdAsc(experimentId: Long, afterId: Long, pageable: Pageable): List<QaAssignmentEntity>
}
