package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.AnalysisPlanEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.VariantEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisPlanRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ConversionLogRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.FeatureDefinitionRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

enum class PreflightArea(val label: String) {
    VARIANTS("변형 설정"), GOAL_EVENT("목표 이벤트 수집 이력"), QA("이 실험의 QA 수집"), SAMPLE_DESIGN("표본 설계"),
    BASELINE("운영값과 대조군"), GUARDRAILS("가드레일 감시와 알림")
}

enum class PreflightState(val label: String) {
    VERIFIED("확인됨"), REVIEW("검토 필요"), MANUAL("직접 확인")
}

enum class PreflightFinding(val state: PreflightState, val message: String) {
    CONTROL_DIFFERS(PreflightState.REVIEW, "대조군과 현재 기준이 다릅니다. 의도한 비교인지 확인하세요."),
    COLLECTION_ONLY(PreflightState.REVIEW, "감시가 꺼진 이벤트는 집계만 합니다. 악화 경보와 채택 차단이 적용되지 않습니다."),
    NOTIFICATION_MISSING(PreflightState.REVIEW, "감시 규칙은 있지만 외부 알림 설정을 확인해야 합니다. Admin에서 경보를 확인하세요."),
    MONITORING_PAUSED(PreflightState.REVIEW, "자동 점검이 꺼져 있습니다. Admin 스케줄러를 켜야 악화 감시와 알림 전송이 실행됩니다."),
    MONITORING_READY(PreflightState.VERIFIED, "모든 이벤트에 감시 규칙과 외부 알림이 설정돼 있습니다. 실제 전달 결과는 감시 이력에서 확인하세요."),
    TOO_FEW_VARIANTS(PreflightState.REVIEW, "비중이 0%보다 큰 변형을 두 개 이상 지정하세요."),
    ZERO_TRAFFIC(PreflightState.REVIEW, "실험 참여 비율이 0%입니다. 노출을 시작할 참여 비율을 확인하세요."),
    CODE_VARIANTS(PreflightState.MANUAL, "운영 서비스에서 각 변형이 서로 다른 경험을 제공하는지 확인하세요."),
    INVALID_VALUES(PreflightState.REVIEW, "현재 기능 정의로 변형의 전달값을 확인할 수 없습니다. 기능 키와 저장된 값을 검토하세요."),
    MATCHING_VALUES(PreflightState.REVIEW, "일부 변형에 같은 값이 전달됩니다. 의도한 비교라면 그대로 진행할 수 있습니다."),
    DIFFERENT_VALUES(PreflightState.VERIFIED, "양수 비중의 변형에 서로 다른 값이 전달됩니다."),
    GOAL_UNSEEN(PreflightState.REVIEW, "목표 이벤트의 귀속된 수집 기록이 없습니다. SDK에서 보내는 이름을 확인하세요."),
    GOAL_QA_CONFIRMED(PreflightState.REVIEW, "운영 수집 이력 없음 · QA 전환 확인됨. 실험 시작 후 운영 수집을 확인하세요."),
    GOAL_OLD(PreflightState.REVIEW, "과거 수집 이력이 있습니다. 최근 30일 내 수집된 기록을 확인하지 못했습니다."),
    GOAL_RECENT(PreflightState.VERIFIED, "최근 30일 내 이 목표 이벤트의 수집 이력이 있습니다. 다른 실험도 포함하므로 이번 연동은 QA에서 확인하세요."),
    QA_NO_ASSIGNMENT(PreflightState.MANUAL, "실험 대상 변형에 만료되지 않은 QA 배정을 등록하세요."),
    QA_INCOMPLETE(PreflightState.REVIEW, "변형별 진단에서 QA를 완료하는 데 필요한 단계를 확인하세요."),
    QA_COMPLETE(PreflightState.VERIFIED, "현재 QA 배정으로 모든 실험 대상 변형의 노출·목표 전환을 확인했습니다."),
    SAMPLE_FIXED(PreflightState.VERIFIED, "필요 표본 수와 운영 기간이 분석 계획에 고정돼 있습니다."),
    SAMPLE_FIXED_WITHOUT_DESIGN(PreflightState.MANUAL, "표본 설계 없이 분석 계획이 고정됐습니다. 현재 계획을 확인하세요."),
    SAMPLE_NOT_SUPPORTED(PreflightState.MANUAL, "표본 계산기는 목표 이벤트와 양수 비중 변형 두 개가 있는 실험을 지원합니다."),
    SAMPLE_LOCKED(PreflightState.MANUAL, "현재 상태에서 표본 설계 입력을 변경할 수 없습니다. 분석 계획을 확인하세요."),
    SAMPLE_MISSING(PreflightState.REVIEW, "기준 전환율과 최소 검출 효과, 예상 일일 노출을 입력해 필요한 표본과 운영 기간을 계산하세요.")
}

enum class PreflightQaStage(val label: String, val nextAction: String? = null) {
    ASSIGNMENT_NEEDED("QA 배정 필요", "이 변형을 확인할 QA 계정을 배정하세요."),
    EXPOSURE_PENDING("노출 미수집", "배정된 QA 계정으로 변형을 표시하고 노출을 기록하세요."),
    CONVERSION_PENDING("목표 전환 미수집", "QA 계정으로 목표 행동을 실행하고 같은 노출 참조로 전환을 기록하세요."),
    RECENT_EXPOSURE_CONVERSION_PENDING("최근 노출의 전환 필요", "최근 QA 노출로 목표 행동을 다시 실행하세요."),
    COMPLETE("노출·전환 확인")
}

data class PreflightQaVariant(
    val name: String,
    val assignmentCount: Long,
    val lastExposureAt: LocalDateTime?,
    val lastConversionAt: LocalDateTime?,
    val stage: PreflightQaStage
)

data class PreflightQaCoverage(val variants: List<PreflightQaVariant>) {
    val total: Int get() = variants.size
    val completed: Int get() = variants.count { it.stage == PreflightQaStage.COMPLETE }
    val exposed: Int get() = variants.count { it.lastExposureAt != null }
    val converted: Int get() = variants.count { it.lastConversionAt != null }
}

data class PreflightCheck(val area: PreflightArea, val finding: PreflightFinding, val evidence: String? = null,
                          val qaCoverage: PreflightQaCoverage? = null)

data class ExperimentPreflight(val experiment: ExperimentEntity, val checkedAt: LocalDateTime, val checks: List<PreflightCheck>,
                               val launch: LaunchReview) {
    val futureStart get() = experiment.startsAt?.isAfter(checkedAt) == true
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
    private val qaCoverage: QaCoverageService,
    private val plans: AnalysisPlanRepository,
    private val launches: LaunchReviewService
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun inspect(experimentId: Long, now: LocalDateTime = LocalDateTime.now(ZoneOffset.UTC)): ExperimentPreflight {
        val experiment = experiments.findById(experimentId).orElseThrow { ExperimentNotFoundException(experimentId) }
        if (experiment.status != ExperimentStatus.DRAFT && experiment.status != ExperimentStatus.SCHEDULED) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "작성 중이거나 예약된 실험에서 시작 전 점검을 사용할 수 있습니다.")
        }
        val variants = experiment.variants.filter { it.weight > 0 }
        val goal = experiment.goalEventName
        val since = now.minusDays(LOOKBACK_DAYS)
        val qa = checkQa(experimentId, variants.map { it.name }, goal, now)
        val qaGoalConfirmed = qa.qaCoverage?.converted?.let { it > 0 } == true
        val plan = plans.findById(experimentId).orElse(null)
        val launch = launches.inspect(experiment, plan)
        val checks = buildList {
            add(checkVariants(experiment, variants))
            if (launch.differences.isNotEmpty())
                add(PreflightCheck(PreflightArea.BASELINE, PreflightFinding.CONTROL_DIFFERS, launch.summary))
            add(checkGoal(goal, since, now, qaGoalConfirmed))
            add(qa)
            add(checkSample(experiment, plan, variants.size))
            if (launch.monitoring.isNotEmpty()) {
                val finding = when {
                    launch.enabledCount < launch.monitoring.size -> PreflightFinding.COLLECTION_ONLY
                    !launch.scheduling -> PreflightFinding.MONITORING_PAUSED
                    launch.monitoring.any { !it.notificationConfigured } -> PreflightFinding.NOTIFICATION_MISSING
                    else -> PreflightFinding.MONITORING_READY
                }
                add(PreflightCheck(PreflightArea.GUARDRAILS, finding, launch.monitoringSummary))
            }
        }
        return ExperimentPreflight(experiment, now, checks, launch)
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

    private fun checkGoal(goal: String, since: LocalDateTime, now: LocalDateTime, qaGoalConfirmed: Boolean): PreflightCheck {
        val area = PreflightArea.GOAL_EVENT
        val last = conversions.lastAttributedEventAt(goal, now)
        if (last == null) {
            val finding = if (qaGoalConfirmed) PreflightFinding.GOAL_QA_CONFIRMED else PreflightFinding.GOAL_UNSEEN
            return PreflightCheck(area, finding, "목표 이벤트 $goal")
        }
        val finding = if (last < since) PreflightFinding.GOAL_OLD else PreflightFinding.GOAL_RECENT
        return PreflightCheck(area, finding, "$goal · 마지막 수집 ${UTC_MINUTES.format(last)}")
    }

    private fun checkQa(id: Long, variants: List<String>, goal: String, now: LocalDateTime): PreflightCheck {
        if (variants.isEmpty()) return PreflightCheck(PreflightArea.QA, PreflightFinding.QA_NO_ASSIGNMENT)
        val coverage = qaCoverage.inspect(id, variants, goal, now)
        val finding = when {
            coverage.variants.none { it.assignmentCount > 0 } -> PreflightFinding.QA_NO_ASSIGNMENT
            coverage.completed == coverage.total -> PreflightFinding.QA_COMPLETE
            else -> PreflightFinding.QA_INCOMPLETE
        }
        return PreflightCheck(PreflightArea.QA, finding, qaCoverage = coverage)
    }

    private fun checkSample(experiment: ExperimentEntity, plan: AnalysisPlanEntity?, variantCount: Int): PreflightCheck {
        val finding = when {
            !plan?.sampleDesignJson.isNullOrBlank() -> PreflightFinding.SAMPLE_FIXED
            plan != null -> PreflightFinding.SAMPLE_FIXED_WITHOUT_DESIGN
            variantCount != 2 -> PreflightFinding.SAMPLE_NOT_SUPPORTED
            experiment.status != ExperimentStatus.DRAFT || experiment.configurationLocked ||
                impressions.existsByExperimentKey(experiment.key) -> PreflightFinding.SAMPLE_LOCKED
            else -> PreflightFinding.SAMPLE_MISSING
        }
        return PreflightCheck(PreflightArea.SAMPLE_DESIGN, finding, plan?.let {
            "주 지표 · ${it.primaryMetric.label} (${it.displayUnit}) · 관측 종료 ${it.outcomeHours}시간 · 수집 대기 ${it.latenessHours}시간"
        })
    }

    companion object {
        const val LOOKBACK_DAYS = 30L
        private val UTC_MINUTES = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
    }
}
