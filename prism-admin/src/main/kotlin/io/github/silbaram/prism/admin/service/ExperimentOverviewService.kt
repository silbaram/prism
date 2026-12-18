package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

data class ExperimentOverview(val users: Long, val progress: Int?, val alert: Boolean, val next: String, val destination: String)

@Service
class ExperimentOverviewService(
    private val impressions: ImpressionLogRepository,
    private val plans: AnalysisPlanRepository,
    private val observations: AnalysisObservationRepository,
    private val qualityAlerts: QualityAlertRepository,
    private val alerts: GuardrailAlertRepository
) {
    private val mapper = jacksonObjectMapper()

    @Transactional(readOnly = true)
    fun hasOpenAlert(id: Long) = id in alerts.openExperimentIds(listOf(id))

    @Transactional(readOnly = true)
    fun hasQualityAlert(id: Long) = id in qualityAlerts.openExperimentIds(listOf(id))

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun forPage(experiments: List<ExperimentEntity>): Map<Long, ExperimentOverview> {
        if (experiments.isEmpty()) return emptyMap()
        val ids = experiments.map { requireNotNull(it.id) }
        val users = impressions.exposureTotals(experiments.map { it.key }).associate { it[0] as String to it[1] as Long }
        val open = alerts.openExperimentIds(ids)
        val quality = qualityAlerts.openExperimentIds(ids)
        val designs = plans.findAllById(ids).associate { it.experimentId to it.sampleDesignJson?.let { json -> mapper.readValue<SampleDesign>(json) } }
        val counts = if (designs.isEmpty()) emptyMap() else observations.progressFor(designs.keys).groupBy { it[0] as Long }
        return experiments.associate { experiment ->
            val id = requireNotNull(experiment.id)
            val exposed = users[experiment.key] ?: 0L
            val groups = counts[id].orEmpty()
            val completed = groups.associate { it[1] as String to it[2] as Long }
            // A surplus in one variant must never hide a shortfall in another.
            val progress = designs[id]?.targets?.minOfOrNull { (name, target) ->
                ((completed[name] ?: 0L) * 100.0 / target).toInt().coerceIn(0, 100)
            }
            val (next, destination) = when {
                id in open -> "가드레일 경보 확인" to "/guardrails"
                id in quality -> "데이터 품질 경보 확인" to "/quality"
                experiment.status == ExperimentStatus.DRAFT -> "시작 전 점검" to "/preflight"
                experiment.status == ExperimentStatus.SCHEDULED -> "예약 확인" to "/preflight"
                groups.any { (it[4] as Long) > 0 } -> "무효 관측 확인" to "/analysis"
                experiment.status == ExperimentStatus.PAUSED -> "중지 사유 확인" to ""
                experiment.status == ExperimentStatus.ENDED && groups.any { (it[3] as Long) > 0 } -> "관측 완료 대기" to "/analysis"
                experiment.status == ExperimentStatus.ENDED -> (experiment.releaseDecision?.label ?: "결과 검토") to ""
                exposed == 0L -> "첫 노출 확인" to "/integration"
                progress == 100 -> "운영 기간 확인" to "/analysis"
                else -> "수집 현황 보기" to "/events"
            }
            id to ExperimentOverview(exposed, progress, id in open || id in quality, next, destination)
        }
    }
}
