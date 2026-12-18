package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QualityAlertEntity
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.*
import java.time.LocalDateTime

interface QualityAlertRepository : JpaRepository<QualityAlertEntity, Long> {
    fun findByExperimentIdAndClosedAtIsNull(id: Long): List<QualityAlertEntity>
    fun findTop20ByExperimentIdOrderByIdDesc(id: Long): List<QualityAlertEntity>

    @Query("SELECT DISTINCT a.experiment.id FROM QualityAlertEntity a WHERE a.experiment.id IN :ids AND a.closedAt IS NULL")
    fun openExperimentIds(ids: Collection<Long>): Set<Long>

    @Query("select max(a.closedAt) from QualityAlertEntity a where a.experiment.id = :id")
    fun lastRecovery(id: Long): LocalDateTime?

    @Modifying(flushAutomatically = true)
    @Query("update QualityAlertEntity a set a.closedAt = :now, a.closeReason = :reason where a.experiment.id = :id and a.closedAt is null")
    fun closeOpen(id: Long, now: LocalDateTime, reason: String): Int

    @Query("""select a.id from QualityAlertEntity a where a.closedAt is null and a.deliveredAt is null
        and a.nextAttemptAt <= :now order by a.nextAttemptAt, a.id""")
    fun due(now: LocalDateTime, page: Pageable): List<Long>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from QualityAlertEntity a where a.id = :id")
    fun lock(id: Long): QualityAlertEntity?
}
