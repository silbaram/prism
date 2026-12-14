package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ImplementationCheckEntity
import org.springframework.data.jpa.repository.JpaRepository

interface ImplementationCheckRepository : JpaRepository<ImplementationCheckEntity, Long> {
    fun findByExperimentId(experimentId: Long): ImplementationCheckEntity?
    fun deleteByExperimentId(experimentId: Long)
}
