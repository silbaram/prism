package io.github.silbaram.prism.infrastructure.analysis

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.AnalysisObservationEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.AnalysisObservationRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.ZoneOffset

@Component
@Transactional(propagation = Propagation.MANDATORY)
class ObservationWriter(private val jdbc: JdbcTemplate, private val observations: AnalysisObservationRepository) {
    /** Batch conflicts must roll back so that each visit can be resolved in order. */
    fun insertNew(rows: List<AnalysisObservationEntity>) = insert(rows, "")

    fun insertOrLock(row: AnalysisObservationEntity): AnalysisObservationEntity {
        // Locking an absent key first lets concurrent first visits take conflicting InnoDB gap locks.
        // Claim it atomically. A duplicate locks the row without replacing its metadata or outcome.
        insert(listOf(row), " ON DUPLICATE KEY UPDATE id=id")
        return checkNotNull(observations.lock(row.id))
    }

    private fun insert(rows: List<AnalysisObservationEntity>, conflict: String) {
        jdbc.update("""INSERT INTO analysis_observations
            (id,experiment_id,user_id,variant,exposure_id,exposed_at,outcome_ends_at,matures_at,
             segments_json,baseline_value,invalid_reason,finalization_attempts) VALUES """ +
            rows.joinToString { "(?,?,?,?,?,?,?,?,?,?,?,0)" } + conflict,
            *rows.flatMap { row ->
                listOf<Any?>(row.id, row.experimentId, row.userId, row.variant, row.exposureId,
                    Timestamp.from(row.exposedAt.toInstant(ZoneOffset.UTC)),
                    Timestamp.from(row.outcomeEndsAt.toInstant(ZoneOffset.UTC)),
                    Timestamp.from(row.maturesAt.toInstant(ZoneOffset.UTC)), row.segmentsJson, row.baselineValue, row.invalidReason)
            }.toTypedArray())
    }
}
