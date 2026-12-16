package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.core.model.FeatureSettings
import org.springframework.stereotype.Service

data class SdkCodeExamples(val java: String, val kotlin: String)

@Service
class SdkGuideService {
    fun examples(experimentKey: String, eventName: String): SdkCodeExamples {
        val javaKey = literal(experimentKey, kotlin = false)
        val javaEvent = literal(eventName, kotlin = false)
        val kotlinKey = literal(experimentKey, kotlin = true)
        val kotlinEvent = literal(eventName, kotlin = true)
        return SdkCodeExamples("""
            import io.github.silbaram.prism.sdk.AssignmentOutcome;
            import io.github.silbaram.prism.sdk.PrismExperimentClient;
            import org.springframework.stereotype.Service;
            import java.util.Map;

            @Service
            public class ExperimentTracking {
                private final PrismExperimentClient experiments;

                public ExperimentTracking(PrismExperimentClient experiments) {
                    this.experiments = experiments;
                }

                // 실험 경험을 실제 제공하는 시점에 호출합니다.
                public AssignmentOutcome expose(String userId, Map<String, Object> attributes) {
                    return experiments.assign(userId, $javaKey, attributes);
                }

                // 업무 처리 성공과 트랜잭션 커밋 후 호출합니다.
                public boolean recordEvent(AssignmentOutcome exposure) {
                    return experiments.track(exposure, $javaEvent);
                }
            }
        """.trimIndent(), """
            import io.github.silbaram.prism.sdk.AssignmentOutcome
            import io.github.silbaram.prism.sdk.PrismExperimentClient
            import org.springframework.stereotype.Service

            @Service
            class ExperimentTracking(private val experiments: PrismExperimentClient) {
                // 실험 경험을 실제 제공하는 시점에 호출합니다.
                fun expose(userId: String, attributes: Map<String, Any> = emptyMap()): AssignmentOutcome =
                    experiments.assign(userId, $kotlinKey, attributes)

                // 업무 처리 성공과 트랜잭션 커밋 후 호출합니다.
                fun recordEvent(exposure: AssignmentOutcome): Boolean =
                    experiments.track(exposure, $kotlinEvent)
            }
        """.trimIndent())
    }

    fun nodeExample(featureKey: String, eventName: String, defaults: Map<String, Any>): String {
        val feature = FeatureSettings.write(mapOf("featureKey" to featureKey, "defaults" to defaults))
        val goal = FeatureSettings.write(mapOf("eventName" to eventName))
        return """
            import { createPrism, exposure, conversion } from '@silbaram/prism'

            const prism = createPrism({
              baseUrl: process.env.PRISM_API_URL,
              apiKey: process.env.PRISM_CLIENT_API_KEY
            })

            // 주문을 만들 때 한 번 평가하고 decision은 서버에 보관합니다.
            export function prepare(userId, attributes = {}) {
              return prism.evaluate({ userId, attributes, ...$feature })
            }

            // 실제 표시와 목표 달성 시 각각 한 번 생성하고 저장한 이벤트를 그대로 재전송하세요.
            export const shown = decision => exposure(decision)
            export const converted = decision => conversion(decision, $goal)
            export const send = event => prism.send(event)
        """.trimIndent()
    }

    fun featureExamples(featureKey: String, eventName: String, defaults: Map<String, Any>): SdkCodeExamples {
        fun value(value: Any, kotlin: Boolean) = if (value is String) literal(value, kotlin) else value.toString()
        val javaDefaults = defaults.entries.joinToString(", ") { (key, default) ->
            "Map.entry(${literal(key, false)}, ${value(default, false)})"
        }
        val kotlinDefaults = defaults.entries.joinToString(", ") { (key, default) ->
            "${literal(key, true)} to ${value(default, true)}"
        }
        return SdkCodeExamples("""
            import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse;
            import io.github.silbaram.prism.sdk.FeatureEvaluation;
            import io.github.silbaram.prism.sdk.PrismClient;
            import org.springframework.stereotype.Service;
            import java.util.Map;

            @Service
            public class FeatureTracking {
                private final PrismClient prism;

                public FeatureTracking(PrismClient prism) {
                    this.prism = prism;
                }

                public FeatureEvaluation prepare(String userId, Map<String, Object> attributes) {
                    return prism.evaluateFeature(userId, ${literal(featureKey, false)}, Map.ofEntries($javaDefaults), attributes);
                }

                // evaluation.getValues()를 실제로 사용한 뒤 호출합니다.
                public AssignmentResponse exposed(FeatureEvaluation evaluation) {
                    return prism.recordFeatureExposure(evaluation);
                }

                // 결제 등 성공 이벤트에 앞서 반환된 노출 참조를 전달하세요.
                public boolean recordEvent(AssignmentResponse exposure) {
                    return exposure != null && prism.trackConversion(exposure, ${literal(eventName, false)});
                }
            }
        """.trimIndent(), """
            import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
            import io.github.silbaram.prism.sdk.FeatureEvaluation
            import io.github.silbaram.prism.sdk.PrismClient
            import org.springframework.stereotype.Service

            @Service
            class FeatureTracking(private val prism: PrismClient) {
                fun prepare(userId: String, attributes: Map<String, Any> = emptyMap()): FeatureEvaluation =
                    prism.evaluateFeature(userId, ${literal(featureKey, true)}, mapOf($kotlinDefaults), attributes)

                // evaluation.values를 실제로 사용한 뒤 호출합니다.
                fun exposed(evaluation: FeatureEvaluation): AssignmentResponse? =
                    prism.recordFeatureExposure(evaluation)

                // 업무 처리 성공과 트랜잭션 커밋 후 호출합니다.
                fun recordEvent(exposure: AssignmentResponse?): Boolean =
                    exposure?.let { prism.trackConversion(it, ${literal(eventName, true)}) } ?: false
            }
        """.trimIndent())
    }

    fun qaExample(experimentKey: String, goalEventName: String): String = buildString {
        appendLine("val preview = prism.evaluateQa(qaUserId, ${literal(experimentKey, true)})")
        appendLine("if (preview != null) {")
        appendLine("    // preview.variant 또는 preview.settings로 QA 경험을 표시합니다.")
        appendLine("    prism.recordQaExposure(preview)")
        appendLine("    // 목표 행동이 성공한 다음 같은 preview를 전달합니다.")
        appendLine("    prism.trackQaConversion(preview, ${literal(goalEventName, true)})")
        append("}")
    }

    // HTML escaping alone cannot prevent a copied value from becoming executable source code.
    private fun literal(value: String, kotlin: Boolean): String = buildString {
        append('"')
        value.forEach { char ->
            append(when (char) {
                '\\' -> "\\\\"
                '"' -> "\\\""
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\t' -> "\\t"
                '\b' -> "\\b"
                '$' -> if (kotlin) "\\$" else "$"
                else -> if (char.code < 32 || char.code == 127) {
                    if (kotlin) "\\u%04x".format(char.code) else "\\%03o".format(char.code)
                } else char.toString()
            })
        }
        append('"')
    }
}
