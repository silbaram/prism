package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.DuplicateExperimentKeyException
import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.admin.exception.InvalidVariantWeightException
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.InvalidVariantWeightsException
import io.github.silbaram.prism.core.model.validateVariantWeights
import io.github.silbaram.prism.core.model.validateExperimentIdentities
import io.github.silbaram.prism.admin.service.dto.ExperimentCreateDto
import io.github.silbaram.prism.admin.service.dto.ExperimentUpdateDto
import io.github.silbaram.prism.admin.service.dto.VariantDto
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ReleaseDecision
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.GuardrailAutomation
import java.time.LocalDateTime
import java.time.ZoneOffset
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.TargetingRuleEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.VariantEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImplementationCheckRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QaAssignmentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailRuleRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.GuardrailAlertRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.QualityAlertRepository
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentChangeEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentChangeRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository

@Service
@Transactional
class ExperimentService(
    private val experimentRepository: ExperimentRepository,
    private val changeRepository: ExperimentChangeRepository,
    private val impressionRepository: ImpressionLogRepository,
    private val population: PopulationService,
    private val features: FeatureDefinitionService,
    private val guardrailRules: GuardrailRuleRepository,
    private val guardrailAlerts: GuardrailAlertRepository,
    private val qualityAlerts: QualityAlertRepository,
    private val reviews: ReleaseReviewService,
    private val launches: LaunchReviewService,
    private val implementationChecks: ImplementationCheckRepository,
    private val qaAssignments: QaAssignmentRepository,
    private val deployment: io.github.silbaram.prism.admin.security.AdminDeployment
) {
    private val mapper = jacksonObjectMapper()

    fun createExperiment(dto: ExperimentCreateDto): ExperimentEntity {
        population.lock()
        population.validateLayer(null, dto.layerKey, dto.layerStart, dto.layerEnd)
        validateExperimentIdentities(dto.key, dto.variants.map { it.name })
        validateUniqueKey(dto.key)
        validateWeights(dto.variants.map { it.weight })
        validateGoal(dto.goalEventName)
        validateOperations(dto.description, dto.trafficAllocation, dto.startsAt, dto.endsAt, dto.guardrailEventNames, dto.goalEventName)
        val rules = dto.targetingRules.map { it.expression }
        validateRules(rules)

        val variants = resolveVariants(dto.featureKey, dto.variants, creating = true)
        val experiment = ExperimentEntity(
            key = dto.key,
            description = dto.description,
            goalEventName = dto.goalEventName,
            status = ExperimentStatus.DRAFT,
            trafficAllocation = dto.trafficAllocation, startsAt = dto.startsAt, endsAt = dto.endsAt,
            guardrailEventNames = dto.guardrailEventNames.toMutableSet(),
            layerKey = dto.layerKey, layerStart = dto.layerStart, layerEnd = dto.layerEnd, stickyBucketing = dto.stickyBucketing,
            featureKey = dto.featureKey
        )

        variants.forEach(experiment::addVariant)

        rules.forEach { experiment.addTargetingRule(TargetingRuleEntity(expression = it)) }

        return saveWithHistory(experiment, "CREATE", null)
    }

    fun updateExperiment(id: Long, expectedVersion: Long, dto: ExperimentUpdateDto): ExperimentEntity {
        population.lock()
        val experiment = findForUpdate(id)
        if (experiment.editVersion != expectedVersion) throw OptimisticLockingFailureException("Experiment changed")
        require(experiment.automation == null || dto.trafficAllocation == experiment.trafficAllocation) {
            "자동화를 해제한 다음 참여 비율을 직접 변경하세요."
        }
        if ((dto.status in reservingStatuses && dto.status != experiment.status) ||
            (experiment.status != ExperimentStatus.DRAFT && dto.trafficAllocation > experiment.trafficAllocation)) {
            deployment.requireApproval()
        }
        require(dto.status != ExperimentStatus.ENDED || experiment.status == ExperimentStatus.ENDED) {
            "실험 상세의 ‘실험 종료’에서 종료를 확인하세요."
        }
        val before = snapshot(experiment)
        val locked = isLocked(experiment)
        validateOperations(dto.description, dto.trafficAllocation, dto.startsAt, dto.endsAt, dto.guardrailEventNames, dto.goalEventName)

        validateExperimentIdentities(dto.key, dto.variants.map { it.name })
        validateWeights(dto.variants.map { it.weight })
        validateGoal(dto.goalEventName)
        val rules = dto.targetingRules.map { it.expression }
        validateRules(rules)
        if (experiment.key != dto.key) validateUniqueKey(dto.key)

        val variants = resolveVariants(dto.featureKey, dto.variants)
        val variantsChanged = variantSettings(experiment.variants) != variantSettings(variants)
        if (locked) {
            require(experiment.featureKey == dto.featureKey && !variantsChanged) {
                "잠긴 실험의 기능 키와 변형 설정은 변경할 수 없습니다."
            }
            require(experiment.layerKey == dto.layerKey && experiment.layerStart == dto.layerStart && experiment.layerEnd == dto.layerEnd &&
                experiment.stickyBucketing == dto.stickyBucketing) { "시작·예약한 실험의 레이어 범위와 배정 유지 정책은 변경할 수 없습니다." }
            require(experiment.key == dto.key && experiment.goalEventName == dto.goalEventName &&
                experiment.targetingRules.map { it.expression } == rules) {
                "시작한 실험의 키, 목표 이벤트, 변형 이름·순서·가중치, 타겟팅은 변경할 수 없습니다. 새 실험을 생성하세요."
            }
            require(java.util.Objects.equals(experiment.startsAt, dto.startsAt) && java.util.Objects.equals(experiment.endsAt, dto.endsAt) &&
                experiment.guardrailEventNames == dto.guardrailEventNames) { "시작·예약한 실험의 기간과 가드레일 지표는 변경할 수 없습니다." }
            require(dto.trafficAllocation >= experiment.trafficAllocation &&
                (experiment.status != ExperimentStatus.ENDED || dto.trafficAllocation == experiment.trafficAllocation)) {
                "참여 비율은 종료 전까지 확대만 가능합니다. 축소하거나 종료 후 변경하려면 새 실험을 생성하세요."
            }
        }
        if (!locked && (variantsChanged || dto.guardrailEventNames != experiment.guardrailEventNames)) {
            val participating = variants.filter { it.weight > 0 }.map { it.name }.toSet()
            val invalid = guardrailRules.findByExperimentIdOrderByEventName(id).firstOrNull {
                it.enabled && (it.eventName !in dto.guardrailEventNames || it.controlVariant !in participating || participating.size < 2)
            }
            require(invalid == null) { "이 변경으로 ‘${invalid?.eventName}’ 감시가 중단됩니다. 가드레일 감시에서 기준을 수정하거나 감시를 해제하세요." }
        }
        validateTransition(experiment, dto.status)
        validateActivation(dto.status, dto.startsAt, dto.endsAt)
        population.validateLayer(id, dto.layerKey, dto.layerStart, dto.layerEnd)
        validateFeatureReservation(id, dto.featureKey, dto.status)

        // Variant replacements already invalidate old QA references through their variant IDs.
        val integrationChanged = experiment.key != dto.key || experiment.featureKey != dto.featureKey ||
            experiment.goalEventName != dto.goalEventName
        if (integrationChanged && !variantsChanged) qaAssignments.invalidateEvidence(id)
        if (integrationChanged || variantsChanged || experiment.description != dto.description ||
            experiment.targetingRules.map { it.expression } != rules) {
            implementationChecks.deleteByExperimentId(id)
        }

        experiment.key = dto.key
        experiment.description = dto.description
        if (!locked) experiment.goalEventName = dto.goalEventName
        changeStatus(experiment, dto.status)
        experiment.configurationLocked = locked || dto.status != ExperimentStatus.DRAFT
        experiment.trafficAllocation = dto.trafficAllocation
        experiment.startsAt = dto.startsAt
        experiment.endsAt = dto.endsAt
        experiment.featureKey = dto.featureKey
        experiment.layerKey = dto.layerKey
        experiment.layerStart = dto.layerStart
        experiment.layerEnd = dto.layerEnd
        experiment.stickyBucketing = dto.stickyBucketing
        if (experiment.guardrailEventNames != dto.guardrailEventNames) {
            experiment.guardrailEventNames.clear()
            experiment.guardrailEventNames.addAll(dto.guardrailEventNames)
        }
        if (variantsChanged) {
            experiment.variants.clear()
            variants.forEach(experiment::addVariant)
        }

        if (experiment.targetingRules.map { it.expression } != rules) {
            experiment.targetingRules.clear()
            rules.forEach { experiment.addTargetingRule(TargetingRuleEntity(expression = it)) }
        }

        return saveWithHistory(experiment, "UPDATE", before)
    }

    fun decideRelease(id: Long, decision: ReleaseDecision, variantId: Long?, editVersion: Long,
                      releaseVersion: Long, endNow: Boolean, exceptionReason: String? = null) {
        population.lock()
        val experiment = findForUpdate(id)
        val feature = features.definition(requireNotNull(experiment.featureKey) { "기능 키가 연결된 실험을 선택하세요." })
        if (experiment.editVersion != editVersion || feature.releaseVersion != releaseVersion) {
            throw OptimisticLockingFailureException("Experiment or live settings changed")
        }
        if (endNow) {
            require(experiment.status != ExperimentStatus.ENDED && decision in setOf(ReleaseDecision.DEFER, ReleaseDecision.KEEP)) { "이미 종료되었거나 종료할 수 없는 요청입니다." }
            endLocked(experiment)
        }
        require(experiment.status == ExperimentStatus.ENDED) { "실험을 종료한 뒤 운영값을 선택하세요." }
        val before = snapshot(experiment)
        var evidence: ReleaseEvidence? = null
        when (decision) {
            ReleaseDecision.ROLLBACK -> {
                require(experiment.releaseDecision == ReleaseDecision.ADOPT && feature.liveExperimentId == id) {
                    "현재 운영 중인 채택만 복구할 수 있습니다."
                }
                feature.liveSettingsJson = experiment.previousLiveSettings
                feature.liveExperimentId = experiment.previousLiveExperimentId
            }
            else -> {
                require(experiment.releaseDecision != ReleaseDecision.ADOPT && experiment.releaseDecision != ReleaseDecision.ROLLBACK) {
                    "이미 채택한 실험입니다. 운영값을 변경하려면 현재 채택을 복구하세요."
                }
                if (decision == ReleaseDecision.ADOPT) {
                    deployment.requireApproval()
                    val variant = requireNotNull(experiment.variants.singleOrNull { it.id == variantId }) { "이 실험에서 채택할 변형을 선택하세요." }
                    evidence = reviews.review(experiment).approve(variant.name, exceptionReason)
                    val json = requireNotNull(variant.settingsJson) { "채택할 변형의 설정값이 없습니다." }
                    require(FeatureSettings.readValues(json) == FeatureSettings.resolve(FeatureSettings.fields(feature.parametersJson), json)) {
                        "변형 설정이 기능 키의 정의와 일치하지 않습니다."
                    }
                    experiment.adoptedVariant = variant.name
                    experiment.previousLiveSettings = feature.liveSettingsJson
                    experiment.previousLiveExperimentId = feature.liveExperimentId
                    feature.liveSettingsJson = json
                    feature.liveExperimentId = id
                }
            }
        }
        experiment.releaseDecision = decision
        saveWithHistory(experiment, "RELEASE_${decision.name}", before, evidence = evidence)
    }

    fun deleteExperiment(id: Long) {
        population.lock()
        val experiment = findForUpdate(id)
        require(!isLocked(experiment)) { "설정이 잠긴 실험은 삭제할 수 없습니다. 종료 상태로 보존하세요." }
        changeRepository.save(ExperimentChangeEntity(experimentId = id, experimentKey = experiment.key,
            action = "DELETE", beforeSnapshot = snapshot(experiment), afterSnapshot = null, actor = currentActor()))
        experimentRepository.delete(experiment)
    }

    @Transactional(readOnly = true)
    fun isCurrentVersion(id: Long, editVersion: Long): Boolean =
        experimentRepository.existsByIdAndEditVersion(id, editVersion)

    @Transactional(readOnly = true)
    fun getExperimentById(id: Long): ExperimentEntity = findByIdOrThrow(id)

    // Read the revision and ordered settings together before handing any data to a provider.
    @Transactional(readOnly = true)
    fun getExperimentWithVariants(id: Long): ExperimentEntity =
        experimentRepository.findWithVariantsById(id) ?: throw ExperimentNotFoundException(id)

    @Transactional(readOnly = true)
    fun isConfigurationLocked(id: Long): Boolean = isLocked(findByIdOrThrow(id))

    @Transactional(readOnly = true)
    fun getAllExperiments(): List<ExperimentEntity> = experimentRepository.findAll()

    @Transactional(readOnly = true)
    fun countByStatus(): Map<ExperimentStatus, Long> =
        experimentRepository.countByStatus().associate { it.status to it.total }

    @Transactional(readOnly = true)
    fun searchExperiments(
        keyword: String?,
        status: ExperimentStatus?,
        pageable: Pageable
    ): Page<ExperimentEntity> {
        return when {
            !keyword.isNullOrBlank() && status != null ->
                experimentRepository.findByKeyContainingAndStatus(keyword, status, pageable)
            !keyword.isNullOrBlank() ->
                experimentRepository.findByKeyContaining(keyword, pageable)
            status != null ->
                experimentRepository.findByStatus(status, pageable)
            else ->
                experimentRepository.findAll(pageable)
        }
    }

    fun startExperiment(id: Long, draftVersion: Long? = null, launchVersion: String? = null,
                        schedule: Boolean = false): ExperimentEntity {
        deployment.requireApproval()
        population.lock() // Audit IDs must follow commit order for SSE revisions.
        val experiment = findForUpdate(id)
        if (draftVersion != null && (experiment.editVersion != draftVersion || experiment.status != ExperimentStatus.DRAFT))
            throw OptimisticLockingFailureException("Draft changed")
        if (draftVersion != null) launches.inspect(experiment).verify(launchVersion)
        if (schedule) require(experiment.status == ExperimentStatus.DRAFT &&
            experiment.startsAt?.isAfter(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)) == true) {
            "예약 시각을 확인하고 다시 점검하세요."
        }
        val target = if (schedule) ExperimentStatus.SCHEDULED else ExperimentStatus.ACTIVE
        val before = snapshot(experiment)
        validateTransition(experiment, target)
        validateExperimentIdentities(experiment.key, experiment.variants.map { it.name })
        validateWeights(experiment.variants.map { it.weight })
        validateGoal(experiment.goalEventName)
        validateActivation(target, experiment.startsAt, experiment.endsAt)
        validateFeatureReservation(id, experiment.featureKey, target)
        validateRules(experiment.targetingRules.map { it.expression })
        validateOperations(experiment.description, experiment.trafficAllocation, experiment.startsAt, experiment.endsAt,
            experiment.guardrailEventNames, experiment.goalEventName)
        changeStatus(experiment, target)
        experiment.configurationLocked = true
        return saveWithHistory(experiment, if (schedule) "SET_SCHEDULE" else "START", before)
    }

    fun configureAutomation(id: Long, editVersion: Long, plan: GuardrailPlan?) {
        population.lock()
        val exp = findForUpdate(id)
        if (exp.editVersion != editVersion) throw OptimisticLockingFailureException("Experiment changed")
        val before = snapshot(exp)
        if (plan == null) {
            require(exp.automation != null) { "실행 중인 자동화가 없습니다." }
            exp.automation = null
            saveWithHistory(exp, "AUTOMATION_OFF", before)
        } else {
            deployment.requireApproval()
            plan.review(exp, launches.inspect(exp))
            exp.automation = GuardrailAutomation(plan.minutes, plan.steps.joinToString(","), LocalDateTime.now(ZoneOffset.UTC))
            saveWithHistory(exp, "AUTOMATION_ON", before)
        }
    }

    // GuardrailService rechecks the data under the population and experiment locks.
    internal fun applyGuardrail(exp: ExperimentEntity, now: LocalDateTime, alertId: Long?) {
        val policy = requireNotNull(exp.automation)
        require(exp.status == ExperimentStatus.ACTIVE && exp.endsAt?.isAfter(now) != false)
        val before = snapshot(exp)
        if (alertId != null) {
            changeStatus(exp, ExperimentStatus.PAUSED, "가드레일 자동 일시중지")
            saveWithHistory(exp, "AUTO_PAUSE", before, "guardrail#$alertId")
        } else {
            exp.trafficAllocation = requireNotNull(policy.next(exp.trafficAllocation))
            exp.automation = policy.copy(stageAt = now)
            saveWithHistory(exp, "AUTO_INCREASE", before, "guardrail")
        }
    }

    fun pauseExperiment(id: Long): ExperimentEntity {
        population.lock() // Audit IDs must follow commit order for SSE revisions.
        val experiment = findForUpdate(id)
        val before = snapshot(experiment)
        validateTransition(experiment, ExperimentStatus.PAUSED)
        changeStatus(experiment, ExperimentStatus.PAUSED)
        experiment.configurationLocked = true
        return saveWithHistory(experiment, "PAUSE", before)
    }

    fun endExperiment(id: Long, expectedVersion: Long): ExperimentEntity {
        population.lock() // Audit IDs must follow commit order for SSE revisions.
        val experiment = findForUpdate(id)
        if (experiment.status == ExperimentStatus.ENDED) return experiment
        if (experiment.editVersion != expectedVersion) throw OptimisticLockingFailureException("Experiment changed")
        return endLocked(experiment)
    }

    private fun endLocked(experiment: ExperimentEntity): ExperimentEntity {
        val before = snapshot(experiment)
        changeStatus(experiment, ExperimentStatus.ENDED)
        experiment.configurationLocked = true
        return saveWithHistory(experiment, "END", before)
    }

    @Transactional(readOnly = true)
    fun wasAutomaticallyPaused(id: Long): Boolean = changeRepository.lastPauseAction(id) == "AUTO_PAUSE"

    @Transactional(readOnly = true)
    fun getChangeHistory(id: Long): List<ExperimentChangeEntity> =
        changeRepository.findTop50ByExperimentIdOrderByIdDesc(id)

    private fun findForUpdate(id: Long): ExperimentEntity =
        experimentRepository.findForUpdate(id) ?: throw ExperimentNotFoundException(id)

    private fun isLocked(experiment: ExperimentEntity): Boolean = experiment.configurationLocked ||
        experiment.status != ExperimentStatus.DRAFT || impressionRepository.existsByExperimentKey(experiment.key)

    private fun changeStatus(experiment: ExperimentEntity, target: ExperimentStatus, cause: String? = null) {
        if (experiment.status == ExperimentStatus.ACTIVE && target != ExperimentStatus.ACTIVE) {
            experiment.automation = null
            val reason = cause ?: if (target == ExperimentStatus.PAUSED) "운영자 일시중지" else "감시 종료"
            val now = LocalDateTime.now(ZoneOffset.UTC)
            guardrailAlerts.closeOpen(experiment.id!!, now, reason)
            qualityAlerts.closeOpen(experiment.id!!, now, reason)
        }
        experiment.status = target
    }

    private fun validateTransition(experiment: ExperimentEntity, target: ExperimentStatus) {
        require(experiment.status != ExperimentStatus.ENDED || target == ExperimentStatus.ENDED) {
            "종료한 실험은 재시작할 수 없습니다. 새 실험을 생성하세요."
        }
        require(!deployment.production || experiment.status != ExperimentStatus.DRAFT || target != ExperimentStatus.PAUSED) {
            "작성 중인 실험은 일시중지할 수 없습니다. 시작 전 점검에서 승인을 요청하세요."
        }
        // A predeclared analysis plan locks the design while it is still an unexposed DRAFT.
        // Remaining in DRAFT for a description edit is distinct from returning after a start.
        require(target != ExperimentStatus.DRAFT || (experiment.status == ExperimentStatus.DRAFT &&
            !impressionRepository.existsByExperimentKey(experiment.key))) {
            "시작했거나 노출이 있는 실험은 DRAFT로 되돌릴 수 없습니다."
        }
    }

    private fun snapshot(experiment: ExperimentEntity, evidence: ReleaseEvidence? = null): String =
        mapper.writeValueAsString(linkedMapOf<String, Any?>(
            "key" to experiment.key, "description" to experiment.description, "goalEventName" to experiment.goalEventName,
            "status" to experiment.status, "configurationLocked" to experiment.configurationLocked,
            "trafficAllocation" to experiment.trafficAllocation, "startsAt" to experiment.startsAt?.toString(),
            "endsAt" to experiment.endsAt?.toString(), "guardrailEventNames" to experiment.guardrailEventNames.sorted(),
            "layerKey" to experiment.layerKey, "layerStart" to experiment.layerStart, "layerEnd" to experiment.layerEnd,
            "stickyBucketing" to experiment.stickyBucketing,
            "featureKey" to experiment.featureKey,
            "releaseDecision" to experiment.releaseDecision, "adoptedVariant" to experiment.adoptedVariant,
            "previousLiveExperimentId" to experiment.previousLiveExperimentId, "previousLiveSettings" to experiment.previousLiveSettings,
            "variants" to experiment.variants.map { linkedMapOf("name" to it.name, "weight" to it.weight, "settings" to it.settingsJson) },
            "targetingRules" to experiment.targetingRules.map { it.expression }
        ).apply {
            experiment.automation?.let {
                put("automation", mapOf("minutes" to it.minutes, "steps" to it.steps, "stageAt" to it.stageAt.toString()))
            }
            if (evidence != null) put("releaseEvidence", evidence)
        })

    private fun saveWithHistory(experiment: ExperimentEntity, action: String, before: String?, actor: String = currentActor(),
                                evidence: ReleaseEvidence? = null): ExperimentEntity {
        val after = snapshot(experiment, evidence)
        if (before == after) return experiment
        experiment.updatedAt = java.time.LocalDateTime.now()
        val saved = experimentRepository.save(experiment)
        changeRepository.save(ExperimentChangeEntity(experimentId = requireNotNull(saved.id), experimentKey = saved.key,
            action = action, beforeSnapshot = before, afterSnapshot = after, actor = actor))
        return saved
    }

    fun advanceSchedule(id: Long, now: java.time.LocalDateTime) {
        population.lock() // Audit IDs must follow commit order for SSE revisions.
        val experiment = experimentRepository.findForUpdate(id) ?: return
        val before = snapshot(experiment)
        when {
            experiment.status in setOf(ExperimentStatus.SCHEDULED, ExperimentStatus.ACTIVE, ExperimentStatus.PAUSED) &&
                experiment.endsAt?.let { now >= it } == true -> changeStatus(experiment, ExperimentStatus.ENDED)
            experiment.status == ExperimentStatus.SCHEDULED && experiment.startsAt?.let { now >= it } == true -> {
                validateExperimentIdentities(experiment.key, experiment.variants.map { it.name })
                validateWeights(experiment.variants.map { it.weight })
                validateRules(experiment.targetingRules.map { it.expression })
                validateGoal(experiment.goalEventName)
                validateOperations(experiment.description, experiment.trafficAllocation, experiment.startsAt, experiment.endsAt,
                    experiment.guardrailEventNames, experiment.goalEventName)
                validateFeatureReservation(id, experiment.featureKey, ExperimentStatus.ACTIVE)
                changeStatus(experiment, ExperimentStatus.ACTIVE)
            }
            else -> return
        }
        experiment.configurationLocked = true
        saveWithHistory(experiment, "SCHEDULE", before, "system:scheduler")
    }

    private fun resolveVariants(featureKey: String?, variants: List<VariantDto>, creating: Boolean = false): List<VariantEntity> {
        val feature = featureKey?.let(features::definition)
        val schema = feature?.let { FeatureSettings.fields(it.parametersJson) }
        val first = if (creating) variants.indexOfFirst { it.weight > 0 } else -1
        require(schema != null || variants.all { it.settingsJson.isBlank() }) { "변형 설정을 입력하려면 기능 키를 선택하세요." }
        return variants.mapIndexed { index, variant ->
            val settings = if (index == first && variant.settingsJson.isBlank()) feature?.liveSettingsJson.orEmpty()
                else variant.settingsJson
            VariantEntity(name = variant.name, weight = variant.weight,
                settingsJson = schema?.let { FeatureSettings.write(FeatureSettings.resolve(it, settings)) })
        }
    }

    private fun variantSettings(variants: List<VariantEntity>) = variants.map { Triple(it.name, it.weight, it.settingsJson) }

    private fun validateFeatureReservation(id: Long, featureKey: String?, status: ExperimentStatus) {
        if (featureKey == null || status !in reservingStatuses) return
        require(!experimentRepository.existsByFeatureKeyAndStatusInAndIdNot(featureKey, reservingStatuses, id)) {
            "이 기능 키에 진행 중이거나 예약된 실험이 있습니다. 해당 실험을 일시중지하거나 종료한 뒤 다시 시도하세요."
        }
    }

    private companion object {
        val reservingStatuses = setOf(ExperimentStatus.ACTIVE, ExperimentStatus.SCHEDULED)
    }

    private fun currentActor(): String = org.springframework.security.core.context.SecurityContextHolder.getContext()
        .authentication?.takeIf { it.isAuthenticated && it !is org.springframework.security.authentication.AnonymousAuthenticationToken }
        ?.name ?: "system"

    private fun validateRules(rules: List<String>) {
        require(rules.size <= 100) { "타겟팅 규칙은 최대 100개입니다." }
        rules.forEach(io.github.silbaram.prism.core.targeting.JsonTargetingEvaluator::validateSyntax)
    }

    private fun validateOperations(description: String, allocation: Int, start: java.time.LocalDateTime?,
                                   end: java.time.LocalDateTime?, guardrails: Set<String>, goal: String) {
        require(description.length <= 255) { "설명은 255자 이하여야 합니다." }
        require(allocation in 0..100) { "참여 비율은 0–100%여야 합니다." }
        require(start == null || end == null || start < end) { "종료 시각은 시작 시각 이후여야 합니다." }
        listOfNotNull(start, end).forEach {
            val instant = it.toInstant(java.time.ZoneOffset.UTC)
            require(instant >= java.time.Instant.ofEpochSecond(1) && instant <= java.time.Instant.ofEpochSecond(Int.MAX_VALUE.toLong()) &&
                it.nano % 1000 == 0) { "시각은 MySQL TIMESTAMP 범위 내의 마이크로초 정밀도 UTC 값이어야 합니다." }
        }
        require(guardrails.size <= 20 && guardrails.all { it.isNotBlank() && it.length <= 255 && it != goal }) {
            "가드레일은 목표와 다른 1–255자 이벤트 이름을 최대 20개 지정하세요."
        }
    }

    private fun validateActivation(status: ExperimentStatus, start: java.time.LocalDateTime?, end: java.time.LocalDateTime?) {
        val now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
        if (status in setOf(ExperimentStatus.SCHEDULED, ExperimentStatus.ACTIVE)) {
            require(end == null || end > now) { "이미 종료 시각이 지난 실험은 시작·예약할 수 없습니다." }
        }
        if (status == ExperimentStatus.SCHEDULED) require(start != null) { "예약 상태에는 시작 시각이 필요합니다." }
        if (status == ExperimentStatus.ACTIVE) require(start == null || start <= now) { "미래에 시작할 실험은 SCHEDULED 상태로 저장하세요." }
    }

    private fun findByIdOrThrow(id: Long): ExperimentEntity =
        experimentRepository.findById(id).orElseThrow { ExperimentNotFoundException(id) }

    private fun validateUniqueKey(key: String) {
        if (experimentRepository.findByKey(key) != null) {
            throw DuplicateExperimentKeyException(key)
        }
    }

    private fun validateWeights(weights: List<Int>) {
        try {
            validateVariantWeights(weights)
        } catch (exception: InvalidVariantWeightsException) {
            throw InvalidVariantWeightException(exception.totalWeight)
        }
    }

    private fun validateGoal(goal: String) {
        require(goal.isNotBlank() && goal.length <= 255) { "목표 이벤트는 1–255자여야 합니다." }
    }
}
