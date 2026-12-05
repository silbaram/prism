package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.LocalDateTime

@Entity
@Table(name = "experiment_qa_assignments",
    uniqueConstraints = [UniqueConstraint(name = "uk_qa_assignment_user", columnNames = ["experiment_id", "user_id"])],
    indexes = [Index(name = "idx_qa_assignment_experiment", columnList = "experiment_id,id")])
class QaAssignmentEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "experiment_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    val experiment: ExperimentEntity,
    @Column(name = "user_id", nullable = false, length = 255)
    var userId: String,
    @Column(nullable = false, length = 255)
    var variant: String,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "expires_at", nullable = false, columnDefinition = "DATETIME(6)")
    var expiresAt: LocalDateTime,
    @Version
    @Column(nullable = false)
    var version: Long? = null
)
