package io.github.silbaram.prism.admin.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.admin.exception.requireValidInput as checkInput
import io.github.silbaram.prism.admin.security.AdminDeployment
import io.github.silbaram.prism.admin.security.ProjectDirectory
import io.github.silbaram.prism.admin.service.dto.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentApprovalRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneOffset

@Service
@Transactional
class ExperimentApprovalService(
    private val directory: ProjectDirectory,
    private val deployment: AdminDeployment, private val population: PopulationService,
    private val approvals: ExperimentApprovalRepository, private val experiments: ExperimentRepository,
    private val service: ExperimentService, private val reviews: ReleaseReviewService,
    private val features: FeatureDefinitionService, private val launches: LaunchReviewService
) {
    private val mapper = jacksonObjectMapper()

    private fun actor(role: String): String {
        val auth = SecurityContextHolder.getContext().authentication
        checkInput(deployment.production && directory.current(auth?.principal) && auth?.authorities?.any { it.authority == role } == true) {
            "운영 환경의 요청자와 승인자 권한을 확인하세요."
        }
        return requireNotNull(auth).name
    }

    private fun current(id: Long, version: Long): ExperimentEntity {
        val exp = experiments.findForUpdate(id)
        if (exp == null || exp.editVersion != version) throw OptimisticLockingFailureException("Experiment changed")
        return exp
    }

    // A team member lookup can precede the experiment lock. Read newly confirmed
    // ledger requests after acquiring that lock, including on MySQL.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun request(id: Long, editVersion: Long, action: ApprovalAction, allocation: Int? = null,
                variantId: Long? = null, releaseVersion: Long? = null, reason: String? = null,
                launchVersion: String? = null, automation: GuardrailPlan? = null) {
        population.lock()
        val requester = actor("ROLE_ADMIN")
        val exp = current(id, editVersion)
        checkInput(!approvals.existsByExperimentIdAndState(id, ApprovalState.PENDING)) {
            "검토 중인 요청이 있습니다. 운영 승인 화면에서 확인하세요."
        }
        val launch = if (action == ApprovalAction.START || action == ApprovalAction.SCHEDULE) launches.inspect(exp) else null
        var evidence: String? = launch?.fingerprint()
        val summary = when (action) {
            ApprovalAction.ADOPT -> {
                val feature = features.definition(requireNotNull(exp.featureKey))
                if (feature.releaseVersion != releaseVersion) throw OptimisticLockingFailureException("Release changed")
                checkInput(exp.releaseDecision !in setOf(ReleaseDecision.ADOPT, ReleaseDecision.ROLLBACK))
                val arm = requireNotNull(exp.variants.find { it.id == variantId })
                val review = reviews.review(exp)
                evidence = mapper.writeValueAsString(review.approve(arm.name, reason))
                "${review.adoptionSummary(arm.name)} · ${feature.key} · ${arm.name} 채택 · ${arm.settingsJson}"
            }
            ApprovalAction.START -> {
                checkInput(exp.status == ExperimentStatus.DRAFT || exp.status == ExperimentStatus.PAUSED)
                checkInput(exp.startsAt?.isAfter(LocalDateTime.now(ZoneOffset.UTC)) != true) { "시작 시각이 미래입니다. 예약 승인을 요청하세요." }
                if (exp.status == ExperimentStatus.DRAFT) requireNotNull(launch).verify(launchVersion)
                "참여 ${exp.trafficAllocation}% · ${exp.goalEventName}"
            }
            ApprovalAction.SCHEDULE -> {
                checkInput(exp.status == ExperimentStatus.DRAFT && exp.startsAt?.isAfter(LocalDateTime.now(ZoneOffset.UTC)) == true) {
                    "작성 중인 실험에 미래의 시작 시각을 먼저 저장하세요."
                }
                requireNotNull(launch).verify(launchVersion)
                "${exp.startsAt} UTC · 참여 ${exp.trafficAllocation}%"
            }
            ApprovalAction.AUTOMATION -> {
                val plan = requireNotNull(automation)
                evidence = mapper.writeValueAsString(plan)
                plan.review(exp, launches.inspect(exp))
            }
            ApprovalAction.INCREASE -> {
                checkInput(exp.automation == null) { "자동화를 먼저 해제하세요." }
                checkInput(exp.status == ExperimentStatus.ACTIVE && allocation != null && allocation in exp.trafficAllocation + 1..100)
                "${exp.trafficAllocation}% → $allocation%"
            }
        }
        approvals.save(ExperimentApproval(experimentId = id, experimentKey = exp.key, editVersion = editVersion,
            action = action, allocation = allocation, variantId = variantId, releaseVersion = releaseVersion,
            reason = reason?.trim()?.takeIf(String::isNotEmpty), evidence = evidence,
            summary = if (launch == null) summary else "$summary · ${launch.summary}", requestedBy = requester))
    }

    // Read rule versions after locking the experiment, even if a writer committed while we waited.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun resolve(id: Long, outcome: ApprovalState, comment: String?) {
        val cancel = outcome == ApprovalState.CANCELLED
        population.lock()
        val user = actor(if (cancel) "ROLE_ADMIN" else "ROLE_APPROVER")
        val request = approvals.findById(id).orElseThrow { IllegalArgumentException("Unknown request") }
        if (request.state != ApprovalState.PENDING) throw OptimisticLockingFailureException("Already resolved")
        checkInput((user == request.requestedBy) == cancel) { "본인 요청은 승인하거나 반려할 수 없습니다." }
        val note = comment?.trim()?.takeIf(String::isNotEmpty)
        checkInput((note?.length ?: 0) <= 500 && (outcome != ApprovalState.REJECTED || note != null)) {
            "반려 사유는 1–500자로 작성하세요."
        }
        checkInput(outcome != ApprovalState.PENDING)
        if (outcome == ApprovalState.APPROVED) apply(request)
        request.state = outcome
        request.decidedAt = LocalDateTime.now(ZoneOffset.UTC)
        request.decidedBy = user
        request.comment = note
    }

    private fun apply(request: ExperimentApproval) {
        val id = request.experimentId
        val exp = current(id, request.editVersion)
        if (request.action == ApprovalAction.START || request.action == ApprovalAction.SCHEDULE)
            launches.inspect(exp).verify(request.evidence)
        when (request.action) {
            ApprovalAction.ADOPT -> {
                val arm = requireNotNull(exp.variants.find { it.id == request.variantId })
                val current = reviews.review(exp).approve(arm.name, request.reason)
                if (mapper.writeValueAsString(current) != request.evidence)
                    throw OptimisticLockingFailureException("Evidence changed")
                service.decideRelease(id, ReleaseDecision.ADOPT, arm.id, exp.editVersion,
                    requireNotNull(request.releaseVersion), false, request.reason)
            }
            ApprovalAction.START, ApprovalAction.SCHEDULE ->
                service.startExperiment(id, schedule = request.action == ApprovalAction.SCHEDULE)
            ApprovalAction.AUTOMATION -> service.configureAutomation(id, exp.editVersion,
                mapper.readValue(requireNotNull(request.evidence), GuardrailPlan::class.java))
            ApprovalAction.INCREASE -> {
                val dto = ExperimentUpdateDto(exp.key, exp.description, exp.goalEventName, exp.status,
                    exp.variants.map { VariantDto(it.name, it.weight, it.settingsJson.orEmpty()) },
                    exp.targetingRules.map { TargetingRuleDto(it.expression) },
                    requireNotNull(request.allocation),
                    exp.startsAt, exp.endsAt, exp.guardrailEventNames.toSet(), exp.layerKey, exp.layerStart,
                    exp.layerEnd, exp.stickyBucketing, exp.featureKey)
                service.updateExperiment(id, exp.editVersion, dto)
            }
        }
    }
}
