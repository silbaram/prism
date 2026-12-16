package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import java.time.LocalDateTime
import java.time.ZoneOffset

enum class ApprovalAction(val label: String) {
    START("시작·재개"), SCHEDULE("예약"), INCREASE("트래픽 확대"), AUTOMATION("가드레일 자동화"), ADOPT("운영값 채택")
}
enum class ApprovalState(val label: String) {
    PENDING("검토 대기"), APPROVED("승인"), REJECTED("반려"), CANCELLED("요청 취소")
}

@Entity
@Table(name = "experiment_approval")
class ExperimentApproval(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    val experimentId: Long,
    val experimentKey: String,
    val editVersion: Long,
    @Enumerated(EnumType.STRING) @Column(length = 20) val action: ApprovalAction,
    val allocation: Int? = null,
    val variantId: Long? = null,
    val releaseVersion: Long? = null,
    @Column(length = 500) val reason: String? = null,
    @Column(columnDefinition = "LONGTEXT") val evidence: String? = null,
    @Column(columnDefinition = "TEXT") val summary: String,
    @Column(length = 100) val requestedBy: String,
    val requestedAt: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC),
    @Enumerated(EnumType.STRING) @Column(length = 20) var state: ApprovalState = ApprovalState.PENDING,
    @Column(length = 100) var decidedBy: String? = null,
    @Column(length = 500) var comment: String? = null,
    var decidedAt: LocalDateTime? = null,
    @Version var version: Long = 0
)
