package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.AdminValidationException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Immutable terms submitted by the author and reviewed again under the experiment lock. */
data class GuardrailPlan(val minutes: Int, val steps: List<Int>, val fingerprint: String) {
    companion object {
        fun parse(minutes: Int, steps: String, fingerprint: String): GuardrailPlan {
            requireValidInput(steps.length <= 100 && steps.all { it in '0'..'9' || it == ',' || it == ' ' }) {
                "참여 비율은 숫자와 쉼표로 입력하세요."
            }
            val targets = if (steps.isBlank()) emptyList() else steps.split(',').map {
                it.trim().toIntOrNull() ?: throw AdminValidationException(
                    "각 단계의 참여 비율을 쉼표로 구분해 입력하세요.")
            }
            return GuardrailPlan(minutes, targets, fingerprint)
        }
    }

    fun review(exp: ExperimentEntity, review: LaunchReview): String {
        review.verify(fingerprint)
        requireValidInput(exp.status == ExperimentStatus.ACTIVE && exp.automation == null &&
            exp.endsAt?.isAfter(LocalDateTime.now(ZoneOffset.UTC)) != false) {
            "자동화가 꺼진 진행 중 실험에서 설정하세요."
        }
        requireValidInput(minutes in 1..10080 && review.enabledCount > 0) {
            "감시 기준을 먼저 켜고 관찰 시간을 1–10080분으로 지정하세요."
        }
        requireValidInput(steps.size <= 16 && (listOf(exp.trafficAllocation) + steps).zipWithNext().all { (a, b) ->
            b in (a + 1)..100
        }) { "현재 비율보다 높은 1–100 사이의 정수를 오름차순으로 최대 16개 입력하세요." }
        requireValidInput(steps.isEmpty() || (exp.trafficAllocation > 0 && review.enabledCount == review.monitoring.size)) {
            "단계별 확대에는 1% 이상의 초기 참여 비율과 모든 가드레일의 감시 기준이 필요합니다."
        }
        val path = (listOf(exp.trafficAllocation) + steps).joinToString(" → ") { "$it%" }
        val rules = review.monitoring.joinToString(" · ") { "${it.event} (${it.description})" }
        val mode = if (steps.isEmpty()) "자동 일시중지만" else "단계별 자동 확대 포함"
        return "$mode · $path · 악화 지속 또는 단계별 관찰 ${minutes}분 · $rules"
    }
}
