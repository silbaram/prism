package io.github.silbaram.prism.core.targeting

/**
 * A/B 테스트의 타겟팅 규칙.
 *
 * 이 클래스는 특정 사용자가 실험 대상인지 판별하는 조건을 정의합니다.
 * 조건은 `prism:v1:` JSON 규칙으로 표현합니다.
 * @see JsonTargetingEvaluator
 * @see UserContext
 */
data class TargetingRule(
    val condition: String
)
