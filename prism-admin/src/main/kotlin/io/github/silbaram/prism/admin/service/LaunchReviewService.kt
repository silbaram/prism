package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.HexFormat

data class SettingDifference(val key: String, val current: Any?, val control: Any?)
data class MonitoringStatus(val event: String, val ruleVersion: Long?, val description: String, val notificationConfigured: Boolean)

data class LaunchReview(
    val experimentId: Long, val editVersion: Long, val releaseVersion: Long?,
    val metric: String, val control: String, val window: String,
    val baseline: String?, val differences: List<SettingDifference>,
    val monitoring: List<MonitoringStatus>, val webhookConfigured: Boolean, val scheduling: Boolean
) {
    val enabledCount get() = monitoring.count { it.ruleVersion != null }
    val monitoringSummary get() = buildList {
        add("감시 규칙 $enabledCount/${monitoring.size}")
        if (!scheduling) add("자동 점검 꺼짐")
        add(if (webhookConfigured) "웹훅 설정됨" else "웹훅 미연결")
    }.joinToString(" · ")
    val summary get() = buildList {
        add("$metric · 대조군 $control · $window")
        if (baseline != null) add(if (differences.isEmpty()) "$baseline 일치"
            else "$baseline 불일치 · " + differences.joinToString { it.key })
        if (monitoring.isNotEmpty()) add(monitoringSummary)
    }.joinToString(" · ")

    // Rules and the live feature can change independently of the draft's edit version.
    fun fingerprint(): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(this)))

    fun verify(expected: String?) {
        if (fingerprint() != expected) throw OptimisticLockingFailureException("Launch conditions changed")
    }

    private companion object { val mapper = jacksonObjectMapper() }
}

@Service
@Transactional(readOnly = true)
class LaunchReviewService(
    private val features: FeatureDefinitionRepository, private val plans: AnalysisPlanRepository,
    private val rules: GuardrailRuleRepository, private val webhook: GuardrailWebhook,
    @param:Value("\${prism.schedule.enabled:true}") private val scheduling: Boolean
) {
    fun inspect(experiment: ExperimentEntity): LaunchReview =
        inspect(experiment, plans.findById(requireNotNull(experiment.id)).orElse(null))

    fun inspect(experiment: ExperimentEntity, plan: AnalysisPlanEntity?): LaunchReview {
        val id = requireNotNull(experiment.id)
        val control = plan?.controlVariant ?: experiment.variants.firstOrNull { it.weight > 0 }?.name
        val variant = experiment.variants.find { it.name == control }
        val feature = experiment.featureKey?.let { features.findById(it).orElse(null) }
        val differences = if (feature != null && variant?.settingsJson != null)
            compareSettings(feature, requireNotNull(variant.settingsJson)) else null
        val baseline = when {
            differences == null -> null
            feature?.liveSettingsJson == null -> "기능 기본값"
            else -> "현재 운영값"
        }
        val events = experiment.guardrailEventNames.sorted()
        val enabled = if (events.isEmpty()) emptyMap() else rules.findByExperimentIdOrderByEventName(id)
            .filter { it.enabled }.associateBy { it.eventName }
        val monitoring = events.map { event ->
            val rule = enabled[event] ?: return@map MonitoringStatus(event, null, "집계만 · 감시 꺼짐", false)
            val configured = webhook.configured && webhook.acceptsRecipient(rule.recipient)
            val delivery = if (configured) "알림 설정됨" else "외부 알림 미설정"
            MonitoringStatus(event, rule.version, "대조군 ${rule.controlVariant} · 변형당 ${rule.minimumUsers}명 · " +
                "${rule.thresholdPoints}%p · ${rule.recipient} · $delivery", configured)
        }
        val metric = plan?.primaryMetric ?: PrimaryMetric.CONVERSION_RATE
        val direction = plan?.direction ?: MetricDirection.INCREASE
        val label = if (plan?.customMetric != null) plan.metricDescription else metric.label
        return LaunchReview(id, experiment.editVersion, feature?.releaseVersion, "$label ${direction.label} 목표",
            control ?: "미지정", plan?.let { "관측 ${it.outcomeHours}시간 · 수집 대기 ${it.latenessHours}시간" }
                ?: "분석 계획 미설정 · 전체 기간", baseline, differences.orEmpty(), monitoring,
            events.isNotEmpty() && webhook.configured, scheduling)
    }

    private fun compareSettings(feature: FeatureDefinitionEntity, json: String): List<SettingDifference>? = try {
        val fields = FeatureSettings.fields(feature.parametersJson)
        val current = FeatureSettings.resolve(fields, feature.liveSettingsJson.orEmpty())
        val control = FeatureSettings.readValues(json)
        if (control != FeatureSettings.resolve(fields, json)) null
        else current.keys.filter { current[it] != control[it] }.map { SettingDifference(it, current[it], control[it]) }
    } catch (_: IllegalArgumentException) {
        // Invalid settings are reported by the variant check. Never label them as a match.
        null
    }
}
