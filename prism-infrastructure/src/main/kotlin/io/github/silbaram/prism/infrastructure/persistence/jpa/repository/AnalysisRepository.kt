package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.*
import java.time.LocalDateTime
import java.math.BigDecimal

interface AnalysisPlanRepository : JpaRepository<AnalysisPlanEntity, Long> {
    @Query("""SELECT a FROM AnalysisPlanEntity a JOIN ExperimentEntity e ON e.id = a.experimentId
        WHERE e.key = :key AND e.goalEventName = :goal""")
    fun forGoal(key: String, goal: String): AnalysisPlanEntity?
}

interface AnalysisSample {
    val id: String
    val variant: String
    val converted: Boolean
    val baselineValue: Double?
    val segmentsJson: String
}

data class MetricOutcomeGroup @JvmOverloads constructor(
    val variant: String, val users: Long, val mean: Double?, val variance: Double?,
    val lastExposure: LocalDateTime, val positiveUsers: Long = 0L,
    val numerator: BigDecimal? = null, val denominator: BigDecimal? = null
)

interface RatioTotals {
    val variant: String
    val users: Long
    val lastExposure: LocalDateTime
    val contributors: Long
    val x: BigDecimal
    val y: BigDecimal
    val xx: BigDecimal
    val xy: BigDecimal
    val yy: BigDecimal
}

interface SampleCohort {
    val variant: String
    val enrolled: Long
    val completed: Long
    val conversions: Long
    val pending: Long
    val invalid: Long
    val firstExposure: LocalDateTime
    val lastExposure: LocalDateTime
}

interface ObservationProgress {
    val variant: String
    val enrolled: Long
    val finalized: Long
    val converted: Long
    val observing: Long
    val collecting: Long
    val ready: Long
    val retrying: Long
    val invalid: Long
}

interface AnalysisObservationRepository : JpaRepository<AnalysisObservationEntity, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("SELECT o FROM AnalysisObservationEntity o WHERE o.id = :id")
    fun lock(id: String): AnalysisObservationEntity?

    @Query("SELECT o.id FROM AnalysisObservationEntity o WHERE o.finalizedAt IS NULL AND o.maturesAt <= :now " +
        "AND (o.finalizationRetryAt IS NULL OR o.finalizationRetryAt <= :now) ORDER BY o.maturesAt, o.id")
    fun due(now: LocalDateTime, pageable: Pageable): List<String>
    @Query("""SELECT o.variant AS variant, COUNT(o) AS enrolled,
        COUNT(o.finalizedAt) AS finalized,
        SUM(CASE WHEN o.finalizedAt IS NOT NULL AND o.outcomeValue > 0 THEN 1 ELSE 0 END) AS converted,
        SUM(CASE WHEN o.finalizedAt IS NULL AND o.outcomeEndsAt > :now THEN 1 ELSE 0 END) AS observing,
        SUM(CASE WHEN o.finalizedAt IS NULL AND o.outcomeEndsAt <= :now AND o.maturesAt > :now
            THEN 1 ELSE 0 END) AS collecting,
        SUM(CASE WHEN o.finalizedAt IS NULL AND o.maturesAt <= :now
            AND (o.finalizationRetryAt IS NULL OR o.finalizationRetryAt <= :now) THEN 1 ELSE 0 END) AS ready,
        SUM(CASE WHEN o.finalizedAt IS NULL AND o.maturesAt <= :now AND o.finalizationRetryAt > :now
            THEN 1 ELSE 0 END) AS retrying,
        SUM(CASE WHEN o.invalidReason IS NOT NULL THEN 1 ELSE 0 END) AS invalid
        FROM AnalysisObservationEntity o WHERE o.experimentId = :id GROUP BY o.variant""")
    fun progress(id: Long, now: LocalDateTime): List<ObservationProgress>
    @Query("""
        SELECT o.variant AS variant, COUNT(o) AS enrolled, MIN(o.exposedAt) AS firstExposure,
               MAX(o.exposedAt) AS lastExposure,
               SUM(CASE WHEN o.invalidReason IS NULL AND o.finalizedAt IS NOT NULL AND o.outcomeValue IS NOT NULL THEN 1 ELSE 0 END) AS completed,
               SUM(CASE WHEN o.invalidReason IS NULL AND o.finalizedAt IS NOT NULL AND o.outcomeValue > 0 THEN 1 ELSE 0 END) AS conversions,
               SUM(CASE WHEN o.finalizedAt IS NULL THEN 1 ELSE 0 END) AS pending,
               SUM(CASE WHEN o.invalidReason IS NOT NULL OR (o.finalizedAt IS NOT NULL AND o.outcomeValue IS NULL) THEN 1 ELSE 0 END) AS invalid
        FROM AnalysisObservationEntity o WHERE o.experimentId = :experimentId GROUP BY o.variant
    """)
    fun sampleCohorts(experimentId: Long): List<SampleCohort>

    @Query("""SELECT o.experimentId, o.variant,
               SUM(CASE WHEN o.invalidReason IS NULL AND o.finalizedAt IS NOT NULL AND o.outcomeValue IS NOT NULL THEN 1 ELSE 0 END),
               SUM(CASE WHEN o.finalizedAt IS NULL THEN 1 ELSE 0 END),
               SUM(CASE WHEN o.invalidReason IS NOT NULL THEN 1 ELSE 0 END)
        FROM AnalysisObservationEntity o WHERE o.experimentId IN :ids GROUP BY o.experimentId, o.variant""")
    fun progressFor(ids: Collection<Long>): List<Array<Any>>

    @Query("""SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.MetricOutcomeGroup(
            o.variant, COUNT(o), AVG(cast(o.outcomeValue as double)), VAR_SAMP(o.outcomeValue), MAX(o.exposedAt),
            SUM(CASE WHEN o.outcomeValue > 0 THEN 1L ELSE 0L END))
        FROM AnalysisObservationEntity o WHERE o.experimentId = :id AND o.finalizedAt IS NOT NULL
            AND o.outcomeValue IS NOT NULL AND o.invalidReason IS NULL GROUP BY o.variant""")
    fun metricOutcomes(id: Long): List<MetricOutcomeGroup>

    // Use the entity mapping for MAX(exposedAt) so the UTC timestamp converter also applies to aggregates.
    // Cast before summing or multiplying to avoid BIGINT overflow for monetary totals and second moments.
    @Query("""SELECT o.variant AS variant, COUNT(o) AS users, MAX(o.exposedAt) AS lastExposure,
            SUM(CASE WHEN o.outcomeDenominator > 0 THEN 1L ELSE 0L END) AS contributors,
            SUM(CAST(o.outcomeValue AS BigDecimal)) AS x,
            SUM(CAST(o.outcomeDenominator AS BigDecimal)) AS y,
            SUM(CAST(o.outcomeValue AS BigDecimal) * o.outcomeValue) AS xx,
            SUM(CAST(o.outcomeValue AS BigDecimal) * o.outcomeDenominator) AS xy,
            SUM(CAST(o.outcomeDenominator AS BigDecimal) * o.outcomeDenominator) AS yy
        FROM AnalysisObservationEntity o WHERE o.experimentId = :id AND o.finalizedAt IS NOT NULL
            AND o.invalidReason IS NULL AND o.outcomeValue IS NOT NULL AND o.outcomeDenominator IS NOT NULL
        GROUP BY o.variant""")
    fun ratioTotals(id: Long): List<RatioTotals>

    @Query("SELECT o.id AS id, o.variant AS variant, (o.outcomeValue > 0) AS converted, o.baselineValue AS baselineValue, o.segmentsJson AS segmentsJson " +
        "FROM AnalysisObservationEntity o WHERE o.experimentId = :experimentId AND o.finalizedAt IS NOT NULL AND o.id > :after ORDER BY o.id")
    fun samples(experimentId: Long, after: String, pageable: Pageable): List<AnalysisSample>
}
