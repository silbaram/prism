package io.github.silbaram.prism.admin.controller

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.silbaram.prism.admin.controller.dto.utcDateTimeInputType
import io.github.silbaram.prism.admin.exception.AdminValidationException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.service.QaAssignmentInput
import io.github.silbaram.prism.admin.service.QaAssignmentService
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.QaAssignmentEntity
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.LocalDateTime
import java.time.format.DateTimeParseException

enum class QaUserIdFormat { TEXT, JSON }

data class QaAssignmentForm(
    val userId: String = "",
    val variant: String = "",
    val expiresAt: String = "",
    val version: String = "",
    val userIdFormat: QaUserIdFormat = QaUserIdFormat.TEXT
) {
    fun input(): QaAssignmentInput {
        val expiry = try {
            LocalDateTime.parse(expiresAt)
        } catch (_: DateTimeParseException) {
            throw AdminValidationException("만료 시각을 UTC 날짜와 시간으로 입력하세요.")
        }
        return QaAssignmentInput(exactUserId(), variant, expiry)
    }

    private fun exactUserId(): String = when (userIdFormat) {
        QaUserIdFormat.TEXT -> {
            requireValidInput(!userId.any(Char::isISOControl)) {
                "줄바꿈이나 제어 문자가 포함된 사용자 ID는 JSON 문자열 형식으로 입력하세요."
            }
            userId
        }
        QaUserIdFormat.JSON -> {
            val parsed = try {
                json.readTree(userId)
            } catch (_: JsonProcessingException) {
                throw AdminValidationException("사용자 ID를 큰따옴표로 감싼 JSON 문자열 하나로 입력하세요.")
            }
            requireValidInput(parsed != null && parsed.isTextual) {
                "사용자 ID를 큰따옴표로 감싼 JSON 문자열 하나로 입력하세요."
            }
            parsed.textValue()
        }
    }

    companion object {
        private val json = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

        fun from(assignment: QaAssignmentEntity): QaAssignmentForm {
            // HTML normalizes line endings and removes a leading textarea newline.
            val escapeId = assignment.userId.any(Char::isISOControl)
            return QaAssignmentForm(
                userId = if (escapeId) json.writeValueAsString(assignment.userId) else assignment.userId,
                variant = assignment.variant,
                expiresAt = assignment.expiresAt.toString(),
                version = assignment.version.toString(),
                userIdFormat = if (escapeId) QaUserIdFormat.JSON else QaUserIdFormat.TEXT
            )
        }
    }
}

@Controller
@RequestMapping("/admin/experiments/{id}/qa")
class QaAssignmentController(private val assignments: QaAssignmentService) {
    @GetMapping
    fun index(@PathVariable id: Long, @RequestParam(required = false) afterId: Long?) =
        page(id, QaAssignmentForm(), afterId = afterId)

    @GetMapping("/{assignmentId}/edit")
    fun edit(@PathVariable id: Long, @PathVariable assignmentId: Long): ModelAndView {
        val current = assignments.get(id, assignmentId)
        return page(id, QaAssignmentForm.from(current), editingId = assignmentId)
    }

    @PostMapping
    fun create(@PathVariable id: Long, @ModelAttribute form: QaAssignmentForm, redirect: RedirectAttributes) =
        save(id, form, redirect, "QA 배정을 등록했습니다.") { assignments.create(id, form.input()) }

    @PostMapping("/{assignmentId}")
    fun update(@PathVariable id: Long, @PathVariable assignmentId: Long, @ModelAttribute form: QaAssignmentForm,
        redirect: RedirectAttributes) =
        save(id, form, redirect, "QA 배정을 수정했습니다.", editingId = assignmentId) {
            assignments.update(id, assignmentId, parseVersion(form.version), form.input())
        }

    @PostMapping("/{assignmentId}/remove")
    fun remove(@PathVariable id: Long, @PathVariable assignmentId: Long, @RequestParam version: String,
        redirect: RedirectAttributes): ModelAndView = try {
        assignments.remove(id, assignmentId, parseVersion(version))
        redirect.addFlashAttribute("qaMessage", "QA 배정을 해제했습니다.")
        ModelAndView("redirect:/admin/experiments/$id/qa")
    } catch (_: OptimisticLockingFailureException) {
        page(id, QaAssignmentForm(), error = conflictMessage, status = HttpStatus.CONFLICT)
    }

    private fun save(id: Long, form: QaAssignmentForm, redirect: RedirectAttributes, success: String,
        editingId: Long? = null, action: () -> Unit): ModelAndView = try {
        action()
        redirect.addFlashAttribute("qaMessage", success)
        ModelAndView("redirect:/admin/experiments/$id/qa")
    } catch (error: AdminValidationException) {
        page(id, form, editingId = editingId, error = error.message, status = HttpStatus.BAD_REQUEST)
    } catch (_: OptimisticLockingFailureException) {
        page(id, form, editingId = editingId, error = conflictMessage, status = HttpStatus.CONFLICT)
    }

    private fun page(id: Long, form: QaAssignmentForm, afterId: Long? = null, editingId: Long? = null,
        error: String? = null, status: HttpStatus = HttpStatus.OK): ModelAndView {
        val page = assignments.list(id, afterId)
        return ModelAndView("experiment/qa-assignments", mapOf(
            "experiment" to page.experiment, "rows" to page.rows, "nextId" to page.nextId, "afterId" to afterId,
            "form" to form, "editingId" to editingId, "formError" to error, "expiryInputType" to utcDateTimeInputType(form.expiresAt)
        ), status)
    }

    private fun parseVersion(value: String): Long = value.toLongOrNull()?.takeIf { it >= 0 }
        ?: throw AdminValidationException("최신 QA 배정 화면을 다시 열어 주세요.")

    private val conflictMessage = "다른 변경이 먼저 저장됐습니다. 최신 QA 배정을 열어 확인하세요."
}
