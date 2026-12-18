package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.GuardrailAlertEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.GuardrailRuleEntity
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

interface GuardrailRuleRepository : JpaRepository<GuardrailRuleEntity, Long> {
    fun findByExperimentIdOrderByEventName(id: Long): List<GuardrailRuleEntity>
    fun findByExperimentIdAndEventName(id: Long, eventName: String): GuardrailRuleEntity?

    @Query("select distinct r.experiment.id from GuardrailRuleEntity r where (r.enabled = true and r.experiment.status = 'ACTIVE') " +
        "or exists (select a.id from GuardrailAlertEntity a where a.rule = r and a.closedAt is null) " +
        "or exists (select q.id from QualityAlertEntity q where q.experiment = r.experiment and q.closedAt is null) order by r.experiment.id")
    fun monitoredExperiments(): List<Long>
}

interface GuardrailAlertRepository : JpaRepository<GuardrailAlertEntity, Long> {
    @Query("SELECT DISTINCT a.rule.experiment.id FROM GuardrailAlertEntity a WHERE a.rule.experiment.id IN :ids AND a.closedAt IS NULL")
    fun openExperimentIds(ids: Collection<Long>): Set<Long>

    fun findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(id: Long): List<GuardrailAlertEntity>
    fun findTop30ByRuleExperimentIdAndClosedAtIsNotNullOrderByIdDesc(id: Long): List<GuardrailAlertEntity>
    @Query("select max(a.closedAt) from GuardrailAlertEntity a where a.rule.experiment.id = :id")
    fun lastRecovery(id: Long): LocalDateTime?

    fun findByRuleIdAndClosedAtIsNull(id: Long): List<GuardrailAlertEntity>

    fun findByIdAndRuleExperimentId(id: Long, experimentId: Long): GuardrailAlertEntity?

    @Modifying(flushAutomatically = true)
    @Query("update GuardrailAlertEntity a set a.closedAt = :now, a.closeReason = :reason where a.closedAt is null and " +
        "a.rule.id in (select r.id from GuardrailRuleEntity r where r.experiment.id = :experimentId)")
    fun closeOpen(experimentId: Long, now: LocalDateTime, reason: String): Int

    @Query("select a.id from GuardrailAlertEntity a where a.deliveredAt is null and a.nextAttemptAt <= :now order by a.nextAttemptAt, a.id")
    fun due(now: LocalDateTime, page: Pageable): List<Long>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from GuardrailAlertEntity a where a.id = :id")
    fun lock(id: Long): GuardrailAlertEntity?
}
