package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.VariantEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisPlanRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ConversionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.FeatureDefinitionRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaAssignmentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaExposureRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

enum class PreflightArea(val label: String) {
    VARIANTS("변형 설정"), GOAL_EVENT("목표 이벤트 수집 이력"), QA("이 실험의 QA 수집"), SAMPLE_DESIGN("표본 설계")
}

enum class PreflightState(val label: String) {
    VERIFIED("확인됨"), REVIEW("검토 필요"), MANUAL("직접 확인")
}

enum class PreflightFinding(val state: PreflightState, val message: String) {
    TOO_FEW_VARIANTS(PreflightState.REVIEW, "비중이 0%보다 큰 변형을 두 개 이상 지정하세요."),
    ZERO_TRAFFIC(PreflightState.REVIEW, "실험 참여 비율이 0%입니다. 노출을 시작할 참여 비율을 확인하세요."),
    CODE_VARIANTS(PreflightState.MANUAL, "운영 서비스에서 각 변형이 서로 다른 경험을 제공하는지 확인하세요."),
    INVALID_VALUES(PreflightState.REVIEW, "현재 기능 정의로 변형의 전달값을 확인할 수 없습니다. 기능 키와 저장된 값을 검토하세요."),
    MATCHING_VALUES(PreflightState.REVIEW, "일부 변형에 같은 값이 전달됩니다. 의도한 비교라면 그대로 진행할 수 있습니다."),
    DIFFERENT_VALUES(PreflightState.VERIFIED, "양수 비중의 변형에 서로 다른 값이 전달됩니다."),
    GOAL_MISSING(PreflightState.REVIEW, "측정할 목표 이벤트를 지정하세요."),
    GOAL_UNSEEN(PreflightState.REVIEW, "목표 이벤트의 귀속된 수집 기록이 없습니다. SDK에서 보내는 이름을 확인하세요."),
    GOAL_QA_CONFIRMED(PreflightState.REVIEW, "운영 수집 이력 없음 · QA 전환 확인됨. 실험 시작 후 운영 수집을 확인하세요."),
    GOAL_OLD(PreflightState.REVIEW, "과거 수집 이력이 있습니다. 최근 30일 내 수집된 기록을 확인하지 못했습니다."),
    GOAL_RECENT(PreflightState.VERIFIED, "최근 30일 내 이 목표 이벤트의 수집 이력이 있습니다."),
    QA_NO_ASSIGNMENT(PreflightState.MANUAL, "실험 대상 변형에 만료되지 않은 QA 배정을 등록하세요."),
    QA_GOAL_MISSING(PreflightState.REVIEW, "목표 이벤트를 지정하면 QA 전환 기록도 확인할 수 있습니다."),
    QA_INCOMPLETE(PreflightState.REVIEW, "변형별 진단에서 QA를 완료하는 데 필요한 단계를 확인하세요."),
    QA_COMPLETE(PreflightState.VERIFIED, "현재 QA 배정으로 모든 실험 대상 변형의 노출·목표 전환을 확인했습니다."),
    SAMPLE_FIXED(PreflightState.VERIFIED, "필요 표본 수와 운영 기간이 분석 계획에 고정돼 있습니다."),
    SAMPLE_FIXED_WITHOUT_DESIGN(PreflightState.MANUAL, "표본 설계 없이 분석 계획이 고정됐습니다. 현재 계획을 확인하세요."),
    SAMPLE_NOT_SUPPORTED(PreflightState.MANUAL, "표본 계산기는 목표 이벤트와 양수 비중 변형 두 개가 있는 실험을 지원합니다."),
    SAMPLE_LOCKED(PreflightState.MANUAL, "현재 상태에서 표본 설계 입력을 변경할 수 없습니다. 분석 계획을 확인하세요."),
    SAMPLE_MISSING(PreflightState.REVIEW, "기준 전환율과 최소 검출 효과, 예상 일일 노출을 입력해 필요한 표본과 운영 기간을 계산하세요.")
}

enum class PreflightQaStage(val label: String) {
    ASSIGNMENT_NEEDED("QA 배정 필요"),
    EXPOSURE_PENDING("노출 미수집"),
    GOAL_NEEDED("목표 이벤트 필요"),
    CONVERSION_PENDING("목표 전환 미수집"),
    RECENT_EXPOSURE_CONVERSION_PENDING("최근 노출의 전환 필요"),
    COMPLETE("노출·전환 확인")
}

data class PreflightQaVariant(
    val name: String,
    val assignmentCount: Long,
    val lastExposureAt: LocalDateTime?,
    val lastConversionAt: LocalDateTime?,
    val stage: PreflightQaStage
)

data class PreflightQaCoverage(val variants: List<PreflightQaVariant>, val goalConfigured: Boolean) {
    val total: Int get() = variants.size
    val exposed: Int get() = variants.count { it.lastExposureAt != null }
    val converted: Int? get() = if (goalConfigured) variants.count { it.lastConversionAt != null } else null
}

data class PreflightCheck(val area: PreflightArea, val finding: PreflightFinding, val evidence: String? = null,
                          val qaCoverage: PreflightQaCoverage? = null)

data class ExperimentPreflight(val experiment: ExperimentEntity, val checkedAt: LocalDateTime, val checks: List<PreflightCheck>) {
    val verifiedCount: Int get() = checks.count { it.finding.state == PreflightState.VERIFIED }
    val reviewCount: Int get() = checks.count { it.finding.state == PreflightState.REVIEW }
    val manualCount: Int get() = checks.size - verifiedCount - reviewCount
    val pending: List<PreflightCheck> get() = checks.filter { it.finding.state != PreflightState.VERIFIED }
        .sortedBy { it.finding.state != PreflightState.REVIEW }
}

@Service
class ExperimentPreflightService(
    private val experiments: ExperimentRepository,
    private val features: FeatureDefinitionRepository,
    private val impressions: ImpressionLogRepository,
    private val conversions: ConversionLogRepository,
    private val qaAssignments: QaAssignmentRepository,
    private val qaExposures: QaExposureRepository,
    private val plans: AnalysisPlanRepository
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun inspect(experimentId: Long, now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)): ExperimentPreflight {
        val experiment = experiments.findById(experimentId).orElseThrow { ExperimentNotFoundException(experimentId) }
        if (experiment.status != ExperimentStatus.DRAFT && experiment.status != ExperimentStatus.SCHEDULED) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "작성 중이거나 예약된 실험에서 시작 전 점검을 사용할 수 있습니다.")
        }
        val variants = experiment.variants.filter { it.weight > 0 }
        val goal = experiment.goalEventName?.takeIf(String::isNotBlank)
        val since = now.minusDays(LOOKBACK_DAYS)
        val qa = checkQa(experimentId, variants.map { it.name }, goal, since, now)
        val qaGoalConfirmed = qa.qaCoverage?.converted?.let { it > 0 } == true
        return ExperimentPreflight(experiment, now, listOf(
            checkVariants(experiment, variants), checkGoal(goal, since, now, qaGoalConfirmed), qa,
            checkSample(experiment, experimentId, variants.size, goal)
        ))
    }

    private fun checkVariants(experiment: ExperimentEntity, variants: List<VariantEntity>): PreflightCheck {
        val area = PreflightArea.VARIANTS
        if (variants.size < 2) return PreflightCheck(area, PreflightFinding.TOO_FEW_VARIANTS)
        if (experiment.trafficAllocation == 0) return PreflightCheck(area, PreflightFinding.ZERO_TRAFFIC)
        val featureKey = experiment.featureKey ?: return PreflightCheck(area, PreflightFinding.CODE_VARIANTS)
        val feature = features.findById(featureKey).orElse(null) ?: return PreflightCheck(area, PreflightFinding.INVALID_VALUES)
        val byValue = try {
            val fields = FeatureSettings.fields(feature.parametersJson)
            val settings = experiment.variants.associateWith { variant ->
                val stored = requireNotNull(variant.settingsJson)
                FeatureSettings.readValues(stored).also { require(it == FeatureSettings.resolve(fields, stored)) }
            }
            variants.groupBy { settings.getValue(it) }
        } catch (_: IllegalArgumentException) {
            return PreflightCheck(area, PreflightFinding.INVALID_VALUES)
        }
        val repeated = byValue.values.filter { it.size > 1 }
        if (repeated.isEmpty()) return PreflightCheck(area, PreflightFinding.DIFFERENT_VALUES)
        val examples = repeated.asSequence().flatten().take(4).joinToString(", ") { it.name }
        val suffix = if (repeated.sumOf { it.size } > 4) " 등" else ""
        return PreflightCheck(area, PreflightFinding.MATCHING_VALUES, "같은 값을 공유하는 변형 $examples$suffix")
    }

    private fun checkGoal(goal: String?, since: LocalDateTime, now: LocalDateTime, qaGoalConfirmed: Boolean): PreflightCheck {
        val area = PreflightArea.GOAL_EVENT
        if (goal == null) return PreflightCheck(area, PreflightFinding.GOAL_MISSING)
        val last = conversions.lastAttributedEventAt(goal, now)
        if (last == null) {
            val finding = if (qaGoalConfirmed) PreflightFinding.GOAL_QA_CONFIRMED else PreflightFinding.GOAL_UNSEEN
            return PreflightCheck(area, finding, "목표 이벤트 $goal")
        }
        val finding = if (last < since) PreflightFinding.GOAL_OLD else PreflightFinding.GOAL_RECENT
        return PreflightCheck(area, finding, "$goal · 마지막 수집 ${UTC_MINUTES.format(last)}")
    }

    private fun checkQa(id: Long, variants: List<String>, goal: String?, since: LocalDateTime, now: LocalDateTime): PreflightCheck {
        val area = PreflightArea.QA
        if (variants.isEmpty()) return PreflightCheck(area, PreflightFinding.QA_NO_ASSIGNMENT)

        val assignments = qaAssignments.countActiveByVariant(id, now, variants).associate { it.variant to it.total }
        val evidence = if (assignments.isEmpty()) emptyMap() else {
            qaExposures.findCurrentEvidence(id, goal, since, now).associateBy { it.variant }
        }
        val rows = variants.map { name ->
            val count = assignments[name] ?: 0L
            val observation = evidence[name]
            val stage = when {
                count == 0L -> PreflightQaStage.ASSIGNMENT_NEEDED
                observation?.lastExposureAt == null -> PreflightQaStage.EXPOSURE_PENDING
                goal == null -> PreflightQaStage.GOAL_NEEDED
                observation.lastConversionAt == null -> PreflightQaStage.CONVERSION_PENDING
                observation.lastConversionFromRecentExposureAt == null -> PreflightQaStage.RECENT_EXPOSURE_CONVERSION_PENDING
                else -> PreflightQaStage.COMPLETE
            }
            PreflightQaVariant(name, count, observation?.lastExposureAt, observation?.lastConversionAt, stage)
        }
        val finding = when {
            assignments.isEmpty() -> PreflightFinding.QA_NO_ASSIGNMENT
            goal == null -> PreflightFinding.QA_GOAL_MISSING
            rows.all { it.stage == PreflightQaStage.COMPLETE } -> PreflightFinding.QA_COMPLETE
            else -> PreflightFinding.QA_INCOMPLETE
        }
        return PreflightCheck(area, finding, qaCoverage = PreflightQaCoverage(rows, goalConfigured = goal != null))
    }

    private fun checkSample(experiment: ExperimentEntity, id: Long, variantCount: Int, goal: String?): PreflightCheck {
        val plan = plans.findById(id).orElse(null)
        val finding = when {
            !plan?.sampleDesignJson.isNullOrBlank() -> PreflightFinding.SAMPLE_FIXED
            plan != null -> PreflightFinding.SAMPLE_FIXED_WITHOUT_DESIGN
            variantCount != 2 || goal == null -> PreflightFinding.SAMPLE_NOT_SUPPORTED
            experiment.status != ExperimentStatus.DRAFT || experiment.configurationLocked ||
                impressions.existsByExperimentKey(experiment.key) -> PreflightFinding.SAMPLE_LOCKED
            else -> PreflightFinding.SAMPLE_MISSING
        }
        return PreflightCheck(PreflightArea.SAMPLE_DESIGN, finding)
    }

    companion object {
        const val LOOKBACK_DAYS = 30L
        private val UTC_MINUTES = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
    }
}
