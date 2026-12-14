package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ImplementationCheckEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImplementationCheckRepository
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneOffset

data class ImplementationChecklist(
    val manual: ImplementationCheckEntity?,
    val qa: PreflightQaCoverage?,
    val live: List<EventStats>?
) {
    // QA is actionable before activation. Expiring QA assignments must not regress live progress.
    val total = 2 + (qa?.total ?: 2 * requireNotNull(live).size)
    val completed = listOf(manual?.implemented, manual?.fallbackVerified).count { it == true } +
        (live?.let { rows -> rows.count { it.exposedUsers > 0 } + rows.count { it.users > 0 } } ?: requireNotNull(qa).completed)
}

@Service
class ImplementationChecklistService(
    private val experiments: ExperimentRepository,
    private val checks: ImplementationCheckRepository,
    private val qaCoverage: QaCoverageService,
    private val analytics: AnalyticsService
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun inspect(id: Long, editVersion: Long): ImplementationChecklist {
        val experiment = experiments.findById(id).orElseThrow { ExperimentNotFoundException(id) }
        if (experiment.editVersion != editVersion) throw OptimisticLockingFailureException("Experiment changed")
        val participating = experiment.variants.filter { it.weight > 0 }.map { it.name }
        val manual = checks.findByExperimentId(id)
        if (experiment.status == ExperimentStatus.DRAFT || experiment.status == ExperimentStatus.SCHEDULED) {
            val coverage = qaCoverage.inspect(id, participating, experiment.goalEventName, LocalDateTime.now(ZoneOffset.UTC))
            return ImplementationChecklist(manual, coverage, null)
        }
        val rows = analytics.getEventStats(experiment.key, experiment.goalEventName)
        return ImplementationChecklist(manual, null, rows.filter { it.variant in participating })
    }

    @Transactional
    fun save(id: Long, editVersion: Long, checkVersion: Long, implemented: Boolean, fallbackVerified: Boolean, actor: String) {
        val experiment = experiments.findForUpdate(id) ?: throw ExperimentNotFoundException(id)
        val current = checks.findByExperimentId(id)
        if (experiment.editVersion != editVersion || (current?.version ?: -1L) != checkVersion) {
            throw OptimisticLockingFailureException("Experiment or implementation checks changed")
        }
        val now = LocalDateTime.now(ZoneOffset.UTC)
        if (current == null) {
            checks.save(ImplementationCheckEntity(experiment = experiment, implemented = implemented,
                fallbackVerified = fallbackVerified, updatedBy = actor, updatedAt = now))
        } else {
            current.implemented = implemented
            current.fallbackVerified = fallbackVerified
            current.updatedBy = actor
            current.updatedAt = now
        }
    }
}
