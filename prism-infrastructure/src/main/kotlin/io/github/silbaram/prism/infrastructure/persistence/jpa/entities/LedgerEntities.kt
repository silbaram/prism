package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.Instant

@Entity
@Table(name = "ledger_batches", uniqueConstraints = [UniqueConstraint(columnNames = ["experiment_id", "digest"])])
class LedgerBatch(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "experiment_id")
    @OnDelete(action = OnDeleteAction.CASCADE) val experiment: ExperimentEntity,
    @Column(length = 64, nullable = false) val digest: String,
    @Column(nullable = false) val submittedAt: Instant,
    @Column(length = 100, nullable = false) val submittedBy: String,
    var requestedAt: Instant? = null,
    @Column(length = 100) var requestedBy: String? = null
)

enum class LedgerState { REVIEW, PENDING, DONE, REJECTED, EXPIRED }

@Entity
@Table(name = "ledger_entries", uniqueConstraints = [UniqueConstraint(columnNames = ["batch_id", "event_id"])])
class LedgerEntry(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "batch_id")
    @OnDelete(action = OnDeleteAction.CASCADE) val batch: LedgerBatch,
    val lineNumber: Int,
    @Column(length = 36, nullable = false) val eventId: String,
    @Column(length = 36, nullable = false) val exposureId: String,
    @Column(length = 36) val purchaseId: String?,
    @Column(nullable = false) val occurredAt: Instant,
    val amountMinor: Long,
    @Column(length = 3, nullable = false) val currency: String,
    val itemCount: Int?,
    @Enumerated(EnumType.STRING) @Column(length = 16, nullable = false) var state: LedgerState = LedgerState.REVIEW,
    var attempts: Int = 0,
    var retryAt: Instant? = null
)
