package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ApprovalState
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentApproval
import org.springframework.data.jpa.repository.JpaRepository

interface ExperimentApprovalRepository : JpaRepository<ExperimentApproval, Long> {
    fun existsByExperimentIdAndState(experimentId: Long, state: ApprovalState): Boolean
    fun findByStateOrderByIdAsc(state: ApprovalState): List<ExperimentApproval>
    fun findTop50ByStateNotOrderByIdDesc(state: ApprovalState): List<ExperimentApproval>
}
