package io.github.silbaram.prism.infrastructure.analysis

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.AnalysisObservationEntity
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.ZoneOffset

@Component
@Transactional(propagation = Propagation.MANDATORY)
class ObservationWriter(
    private val jdbc: JdbcTemplate,
    @Value("\${spring.datasource.driver-class-name}") driver: String
) {
    private companion object {
        val columns = listOf("id", "experiment_id", "user_id", "variant", "exposure_id", "exposed_at", "outcome_ends_at",
            "matures_at", "segments_json", "baseline_value", "invalid_reason", "finalization_attempts")
        val insert = "INSERT INTO analysis_observations (${columns.joinToString()}) VALUES "
    }

    private val reconcile = conflictClause(driver == "org.h2.Driver")

    // MySQL 8.4 supports a row alias. H2's MySQL mode exposes incoming values via VALUES(column).
    private fun conflictClause(h2: Boolean): String {
        val alias = if (h2) "" else " AS incoming (${columns.joinToString { "new_$it" }})"
        fun incoming(column: String) = if (h2) "VALUES($column)" else "incoming.new_$column"
        val variant = incoming("variant")
        val at = incoming("exposed_at")
        val earlier = "variant = $variant AND finalized_at IS NULL AND exposed_at > $at"
        // MySQL evaluates assignments left to right. Keep exposed_at last to compare the original time.
        val replace = listOf("exposure_id", "outcome_ends_at", "matures_at", "segments_json", "baseline_value", "exposed_at")
            .joinToString { column -> "$column = CASE WHEN $earlier THEN ${incoming(column)} ELSE $column END" }
        return """$alias ON DUPLICATE KEY UPDATE
            invalid_reason = CASE
                WHEN variant <> $variant THEN 'MULTIPLE_VARIANTS'
                WHEN exposed_at > $at AND finalized_at IS NOT NULL THEN 'LATE_EARLIER_EXPOSURE'
                WHEN exposed_at > $at THEN COALESCE(${incoming("invalid_reason")}, invalid_reason)
                ELSE invalid_reason END,
            $replace"""
    }

    // Same lock order as AnalysisFinalizer. Late events need the recorder's exact stored-time checks.
    fun lockPending(ids: Set<String>): Boolean {
        require(ids.isNotEmpty())
        val pending = jdbc.query(
            """SELECT finalized_at FROM analysis_observations
               WHERE id IN (${ids.joinToString { "?" }}) ORDER BY id FOR UPDATE""",
            { rs, _ -> rs.getTimestamp("finalized_at") == null }, *ids.toTypedArray())
        return pending.size == ids.size && pending.all { it }
    }

    fun enroll(row: AnalysisObservationEntity) = enrollBatch(listOf(row))

    /** Resolve each visit against its own incoming row in a single statement, including repeated identities. */
    fun enrollBatch(rows: List<AnalysisObservationEntity>) = write(rows, reconcile)

    /** DIRECT conflicts must roll back so that each visit can be resolved in order. */
    fun insertNew(rows: List<AnalysisObservationEntity>) = write(rows, "")

    private fun write(rows: List<AnalysisObservationEntity>, conflict: String) {
        if (rows.isEmpty()) return
        jdbc.update(insert + rows.joinToString { "(?,?,?,?,?,?,?,?,?,?,?,0)" } + conflict,
            *rows.flatMap { row ->
                listOf<Any?>(row.id, row.experimentId, row.userId, row.variant, row.exposureId,
                    Timestamp.from(row.exposedAt.toInstant(ZoneOffset.UTC)),
                    Timestamp.from(row.outcomeEndsAt.toInstant(ZoneOffset.UTC)),
                    Timestamp.from(row.maturesAt.toInstant(ZoneOffset.UTC)), row.segmentsJson, row.baselineValue, row.invalidReason)
            }.toTypedArray())
    }
}
