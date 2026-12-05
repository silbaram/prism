package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaAssignmentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaAssignmentRepository
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.time.ZoneOffset

data class QaAssignmentInput(val userId: String, val variant: String, val expiresAt: LocalDateTime)
enum class QaAssignmentState { AVAILABLE, EXPIRED, REMOVED_VARIANT }
data class QaAssignmentRow(val assignment: QaAssignmentEntity, val state: QaAssignmentState)
data class QaAssignmentPage(val experiment: ExperimentEntity, val rows: List<QaAssignmentRow>, val nextId: Long?)

@Service
@Transactional
class QaAssignmentService(private val experiments: ExperimentRepository, private val assignments: QaAssignmentRepository) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(experimentId: Long, afterId: Long?, now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)): QaAssignmentPage {
        requireValidInput(afterId == null || afterId > 0) { "다음 페이지 번호를 확인하세요." }
        val experiment = experiments.findById(experimentId).orElseThrow { ExperimentNotFoundException(experimentId) }
        val variants = experiment.variants.map { it.name }.toSet()
        val page = assignments.findByExperimentIdAndIdGreaterThanOrderByIdAsc(experimentId, afterId ?: 0, PageRequest.of(0, 51))
        val rows = page.take(50).map { assignment ->
            val state = when {
                assignment.expiresAt <= now -> QaAssignmentState.EXPIRED
                assignment.variant !in variants -> QaAssignmentState.REMOVED_VARIANT
                else -> QaAssignmentState.AVAILABLE
            }
            QaAssignmentRow(assignment, state)
        }
        return QaAssignmentPage(experiment, rows, rows.lastOrNull()?.assignment?.id?.takeIf { page.size > 50 })
    }

    @Transactional(readOnly = true)
    fun get(experimentId: Long, assignmentId: Long): QaAssignmentEntity =
        assignments.findByIdAndExperimentId(assignmentId, experimentId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "이 실험의 QA 배정을 찾을 수 없습니다.")

    fun create(experimentId: Long, input: QaAssignmentInput) {
        val experiment = lockExperiment(experimentId)
        validate(experimentId, experiment, input, assignmentId = null)
        assignments.save(QaAssignmentEntity(experiment = experiment, userId = input.userId, variant = input.variant,
            expiresAt = input.expiresAt))
    }

    fun update(experimentId: Long, assignmentId: Long, version: Long, input: QaAssignmentInput) {
        val experiment = lockExperiment(experimentId)
        val assignment = get(experimentId, assignmentId)
        checkVersion(assignment, version)
        validate(experimentId, experiment, input, assignmentId)
        assignment.userId = input.userId
        assignment.variant = input.variant
        assignment.expiresAt = input.expiresAt
    }

    fun remove(experimentId: Long, assignmentId: Long, version: Long) {
        lockExperiment(experimentId)
        val assignment = get(experimentId, assignmentId)
        checkVersion(assignment, version)
        assignments.delete(assignment)
    }

    // Serialize writes per experiment, including concurrent edits to its variant definitions.
    private fun lockExperiment(experimentId: Long): ExperimentEntity =
        experiments.findForUpdate(experimentId) ?: throw ExperimentNotFoundException(experimentId)

    private fun validate(experimentId: Long, experiment: ExperimentEntity, input: QaAssignmentInput, assignmentId: Long?) {
        requireValidInput(input.userId.isNotBlank() && input.userId.length <= 255) { "사용자 ID를 1–255자로 입력하세요." }
        requireValidInput(Charsets.UTF_8.newEncoder().canEncode(input.userId)) {
            "사용자 ID에 저장할 수 없는 유니코드 문자가 있습니다."
        }
        requireValidInput(experiment.variants.any { it.name == input.variant }) { "현재 실험의 변형을 선택하세요." }
        requireValidInput(input.expiresAt > LocalDateTime.now(ZoneOffset.UTC) &&
            input.expiresAt.year <= 9999 && input.expiresAt.nano % 1000 == 0) {
            "만료 시각은 미래의 UTC 시각으로 입력하세요. 소수점은 최대 6자리입니다."
        }
        val existing = assignments.findByExperimentIdAndUserId(experimentId, input.userId)
        requireValidInput(existing == null || existing.id == assignmentId) {
            "이미 등록된 사용자 ID입니다. 목록에서 기존 QA 배정을 수정하세요."
        }
    }

    private fun checkVersion(assignment: QaAssignmentEntity, version: Long) {
        if (assignment.version != version) throw OptimisticLockingFailureException("QA assignment changed")
    }
}
