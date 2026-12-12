package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PopulationPolicyEntity
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import jakarta.persistence.LockModeType
import org.springframework.stereotype.Repository

interface ExperimentStatusCount {
    val status: ExperimentStatus
    val total: Long
}

interface AssignmentRow {
    val experiment: ExperimentEntity
    val policy: PopulationPolicyEntity
    val planId: Long?
}

@Repository
interface ExperimentRepository : JpaRepository<ExperimentEntity, Long> {
    @Query("SELECT DISTINCT e.goalEventName FROM ExperimentEntity e WHERE e.goalEventName LIKE :pattern ESCAPE '!' ORDER BY e.goalEventName")
    fun findGoalNames(pattern: String, pageable: Pageable): List<String>

    @Query("SELECT DISTINCT g FROM ExperimentEntity e JOIN e.guardrailEventNames g WHERE g LIKE :pattern ESCAPE '!' ORDER BY g")
    fun findGuardrailNames(pattern: String, pageable: Pageable): List<String>

    fun existsByFeatureKeyAndStatusInAndIdNot(featureKey: String, statuses: Set<ExperimentStatus>, id: Long): Boolean

    fun findAllByLayerKey(layerKey: String): List<ExperimentEntity>
    @Query("SELECT e.id FROM ExperimentEntity e WHERE (e.status = 'SCHEDULED' AND e.startsAt <= :now) OR " +
        "(e.status IN ('SCHEDULED', 'ACTIVE', 'PAUSED') AND e.endsAt <= :now)")
    fun findScheduleCandidates(now: java.time.LocalDateTime): List<Long>
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM ExperimentEntity e WHERE e.id = :id")
    fun findForUpdate(id: Long): ExperimentEntity?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM ExperimentEntity e WHERE e.key = :key")
    fun findByKeyForUpdate(key: String): ExperimentEntity?
    fun findByKey(key: String): ExperimentEntity?

    // Fetch one ordered collection here. Fetching the targeting rules as well would multiply the rows.
    @Query("""SELECT e AS experiment, p AS policy, a.experimentId AS planId
        FROM ExperimentEntity e LEFT JOIN FETCH e.variants
        JOIN PopulationPolicyEntity p ON p.id = 1
        LEFT JOIN AnalysisPlanEntity a ON a.experimentId = e.id
        WHERE e.key = :key AND e.status = 'ACTIVE' AND e.featureKey IS NULL""")
    fun assignmentRows(key: String): List<AssignmentRow>

    fun findAllByStatus(status: ExperimentStatus): List<ExperimentEntity>

    @Query("SELECT e.status AS status, COUNT(e) AS total FROM ExperimentEntity e GROUP BY e.status")
    fun countByStatus(): List<ExperimentStatusCount>

    // 페이지네이션 및 검색을 위한 메서드
    fun findByKeyContaining(key: String, pageable: Pageable): Page<ExperimentEntity>
    fun findByStatus(status: ExperimentStatus, pageable: Pageable): Page<ExperimentEntity>
    fun findByKeyContainingAndStatus(key: String, status: ExperimentStatus, pageable: Pageable): Page<ExperimentEntity>
}
