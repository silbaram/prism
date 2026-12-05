package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaAssignmentEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository

interface QaAssignmentRepository : JpaRepository<QaAssignmentEntity, Long> {
    fun findByIdAndExperimentId(id: Long, experimentId: Long): QaAssignmentEntity?
    fun findByExperimentIdAndUserId(experimentId: Long, userId: String): QaAssignmentEntity?
    fun findByExperimentIdAndIdGreaterThanOrderByIdAsc(experimentId: Long, afterId: Long, pageable: Pageable): List<QaAssignmentEntity>
}
