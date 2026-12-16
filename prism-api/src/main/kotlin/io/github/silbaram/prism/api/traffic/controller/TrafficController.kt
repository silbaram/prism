package io.github.silbaram.prism.api.traffic.controller

import io.github.silbaram.prism.api.traffic.application.port.`in`.AssignVariantCommand
import io.github.silbaram.prism.api.traffic.application.port.`in`.AssignVariantUseCase
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import io.github.silbaram.prism.common.rest.ResponseCode
import io.github.silbaram.prism.api.traffic.AssignmentAdmission
import io.github.silbaram.prism.api.traffic.AssignmentBusy
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.http.HttpStatus
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentRequest

/**
 * 트래픽 분배 컨트롤러 (Inbound Adapter).
 *
 * 헥사고날 아키텍처의 Inbound Adapter로, REST API를 통해
 * 외부 요청을 받아 Use Case로 전달하는 역할을 합니다.
 *
 * ## 책임
 * - HTTP 요청 파라미터 검증 및 파싱
 * - Use Case 호출
 * - 도메인 결과를 REST 응답(DTO)으로 변환
 *
 * ## 비즈니스 로직 분리
 * 컨트롤러는 비즈니스 로직을 포함하지 않으며, 단순히
 * 웹 계층과 애플리케이션 계층을 연결하는 어댑터 역할만 수행합니다.
 */
@RestController
@RequestMapping("/v1/assign")
class TrafficController(
    private val assignVariantUseCase: AssignVariantUseCase,
    private val admission: AssignmentAdmission
) {

    @PostMapping
    fun assign(@RequestBody request: AssignmentRequest): AssignmentResponse =
        assign(AssignVariantCommand(request.userId, request.experimentKey, request.supportedVariants))

    private fun assign(command: AssignVariantCommand): AssignmentResponse {
        val result = admission.execute { assignVariantUseCase.assignVariant(command) }

        // 3단계: 도메인 결과를 REST 응답으로 변환
        return if (result.success) {
            AssignmentResponse(
                userId = result.userId,
                experimentKey = result.experimentKey,
                variant = result.variantName,
                resultCode = ResponseCode.SUCCESS.code,
                resultMessage = ResponseCode.SUCCESS.message,
                remoteImpressionId = result.impressionId
            )
        } else {
            AssignmentResponse(
                userId = result.userId,
                experimentKey = result.experimentKey,
                variant = null,
                resultCode = ResponseCode.EXPERIMENT_NOT_FOUND.code,
                resultMessage = ResponseCode.EXPERIMENT_NOT_FOUND.message
            )
        }
    }

    @ExceptionHandler(AssignmentBusy::class)
    fun overloaded(): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, "1")
            .cacheControl(CacheControl.noStore())
            .body(mapOf("code" to "ASSIGNMENT_BUSY", "message" to "Assignment temporarily unavailable"))

    @ExceptionHandler(IllegalArgumentException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun invalidRequest(exception: IllegalArgumentException): Map<String, String> =
        mapOf("message" to (exception.message ?: "Invalid assignment request"))
}
