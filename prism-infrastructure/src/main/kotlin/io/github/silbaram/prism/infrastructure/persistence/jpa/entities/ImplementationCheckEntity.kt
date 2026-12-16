package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.LocalDateTime

/** Shared manual confirmations only. Request text and automatically observed events stay separate. */
@Entity
@Table(name = "experiment_implementation_checks")
class ImplementationCheckEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "experiment_id", unique = true, nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    val experiment: ExperimentEntity,
    var implemented: Boolean,
    var fallbackVerified: Boolean,
    var updatedBy: String,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(columnDefinition = "DATETIME(6)")
    var updatedAt: LocalDateTime,
    @Version
    var version: Long? = null
)
