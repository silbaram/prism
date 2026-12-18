package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.*
import java.time.LocalDateTime

interface PipelineInboxRepository : JpaRepository<PipelineInboxEntity, String> {
    @Query("""SELECT count(case when p.status = 'PENDING' then 1 end) as pending,
        count(case when p.status = 'PENDING' and p.retryAt <= :now then 1 end) as due,
        count(case when p.status = 'PENDING' and p.attempts > 0 then 1 end) as attempted,
        count(case when p.status = 'DONE' then 1 end) as completed,
        count(case when p.status = 'REJECTED' then 1 end) as rejected,
        min(case when p.status = 'PENDING' then p.createdAt end) as oldest
        FROM PipelineInboxEntity p""")
    fun diagnostics(now: LocalDateTime): InboxCounts
    fun existsByStatusAndCreatedAtLessThanEqual(status: String, cutoff: LocalDateTime): Boolean

    @Query("SELECT p.id FROM PipelineInboxEntity p WHERE p.status = 'PENDING' AND p.retryAt <= :now ORDER BY p.retryAt, p.id")
    fun due(now: LocalDateTime, pageable: Pageable): List<String>
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("SELECT p FROM PipelineInboxEntity p WHERE p.id = :id")
    fun lock(id: String): PipelineInboxEntity?
}
interface PipelineOutboxRepository : JpaRepository<PipelineOutboxEntity, String> {
    @Query("""SELECT count(p) as pending, count(case when p.kind = 'WAREHOUSE' then 1 end) as warehouse,
        count(case when p.kind = 'DEAD_LETTER' then 1 end) as deadLetter, min(p.createdAt) as oldest
        FROM PipelineOutboxEntity p""")
    fun diagnostics(): OutboxCounts

    @Query("SELECT p.id FROM PipelineOutboxEntity p ORDER BY p.id") fun pending(pageable: Pageable): List<String>
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("SELECT p FROM PipelineOutboxEntity p WHERE p.id = :id")
    fun lock(id: String): PipelineOutboxEntity?
}

interface InboxCounts {
    val pending: Long
    val due: Long
    val attempted: Long
    val completed: Long
    val rejected: Long
    val oldest: LocalDateTime?
}

interface OutboxCounts {
    val pending: Long
    val warehouse: Long
    val deadLetter: Long
    val oldest: LocalDateTime?
}
