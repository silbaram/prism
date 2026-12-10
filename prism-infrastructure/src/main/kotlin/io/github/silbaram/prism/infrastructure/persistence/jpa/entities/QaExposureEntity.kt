package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.LocalDateTime

@Entity
@Table(name = "experiment_qa_exposures",
    indexes = [Index(name = "idx_qa_exposure_assignment", columnList = "assignment_id,assignment_version,exposed_at")])
class QaExposureEntity(
    @Id
    @Column(length = 36)
    val id: String,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "assignment_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    val assignment: QaAssignmentEntity,

    @Column(name = "assignment_version", nullable = false)
    val assignmentVersion: Long,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "variant_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    val variant: VariantEntity,

    @Column(name = "goal_event_name", nullable = false)
    val goalEventName: String,

    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "exposed_at", nullable = false, columnDefinition = "DATETIME(6)")
    val exposedAt: LocalDateTime,

    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "converted_at", columnDefinition = "DATETIME(6)")
    var convertedAt: LocalDateTime? = null
)
