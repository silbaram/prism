package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.*
import java.time.Instant

interface LedgerBatchRepository : JpaRepository<LedgerBatch, Long> {
    fun findByExperimentIdAndDigest(experimentId: Long, digest: String): LedgerBatch?
    fun findTop20ByExperimentIdOrderByIdDesc(experimentId: Long): List<LedgerBatch>
    fun findByIdAndExperimentId(id: Long, experimentId: Long): LedgerBatch?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from LedgerBatch b where b.id = :id and b.experiment.id = :experimentId")
    fun lock(id: Long, experimentId: Long): LedgerBatch?
}

interface LedgerEntryRepository : JpaRepository<LedgerEntry, Long> {
    fun findAllByBatchIdOrderByLineNumber(batchId: Long): List<LedgerEntry>

    fun findAllByBatchIdAndEventIdIn(batchId: Long, eventIds: Collection<String>): List<LedgerEntry>

    // A committed receipt permanently reserves the ID, even if the worker is still backing off.
    // A different payload is a conflict in the ledger report, never another pending conversion.
    @Query("""select count(distinct e.eventId) from LedgerEntry e join e.batch b
        where b.experiment.id = :experimentId and e.state = 'PENDING'
          and (:cutoff is null or b.requestedAt <= :cutoff)
          and not exists (select r.eventId from EventReceiptEntity r where r.eventId = e.eventId)""")
    fun countPending(experimentId: Long, cutoff: Instant? = null): Long

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from LedgerEntry e where e.state = 'PENDING' and e.retryAt <= :now order by e.retryAt, e.id")
    fun due(now: Instant, page: Pageable): List<LedgerEntry>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from LedgerEntry e where e.id in :ids order by e.id")
    fun lock(ids: Collection<Long>): List<LedgerEntry>
}

interface RefundRepository : JpaRepository<RevenueRefundEntity, String>
