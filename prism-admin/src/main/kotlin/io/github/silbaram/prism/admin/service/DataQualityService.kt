package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentChangeRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.PipelineInboxRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.LedgerEntryRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset

data class VariantQuality(
    val variant: String, val weight: Int, val users: Long, val stageUsers: Long, val recent: Long,
    val lastExposure: LocalDateTime?, val missing: Long, val conflicts: Long, val crossed: Long,
    val lateExposures: Long, val lateConversions: Long, val future: Long, val silent: Boolean
) {
    val findings = buildList {
        if (weight == 0 && users > 0) add("배정 대상 밖 노출")
        if (silent) add(if (users == 0L) "노출 미관측" else "최근 노출 없음")
        if (missing > 0) add("참조 노출 미수신 ${missing}건")
        if (conflicts > 0) add("귀속 충돌 ${conflicts}건")
        if (crossed > 0) add("복수 변형 노출 ${crossed}명")
        if (lateExposures + lateConversions > 0) add("수집 지연 ${lateExposures + lateConversions}건")
        if (future > 0) add("미래 시각 ${future}건")
    }
}

data class QualityReport(
    val checkedAt: LocalDateTime, val windowMinutes: Long, val delaySeconds: Long, val rows: List<VariantQuality>,
    val srm: SrmResult, val stageSrm: SrmResult?, val pipeline: PipelineObservationState, val pipelineIssue: String?,
    val ledgerDelayed: Boolean
) {
    val users = rows.sumOf { it.users }
    val stageUsers = rows.sumOf { it.stageUsers }
    val issues = buildList {
        pipelineIssue?.let { add(it) }
        if (ledgerDelayed) add("주문·환불 원장에 반영 요청 후 ${delaySeconds}초 이상 대기 중인 거래가 있습니다.")
        if (srm.status in setOf(SrmStatus.MISMATCH, SrmStatus.INVALID_DATA)) add("누적 · ${srm.message}")
        if (stageSrm != null && stageSrm.status in setOf(SrmStatus.MISMATCH, SrmStatus.INVALID_DATA))
            add("현재 단계 · ${stageSrm.message}")
        for (row in rows) if (row.findings.isNotEmpty()) add("${row.variant} · ${row.findings.joinToString()}")
    }
    val waiting = srm.status == SrmStatus.INSUFFICIENT_DATA || stageSrm?.status == SrmStatus.INSUFFICIENT_DATA
    val canExpand = issues.isEmpty() && !waiting
}

@Service
class DataQualityService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val changes: ExperimentChangeRepository,
    private val inbox: PipelineInboxRepository,
    private val ledger: LedgerEntryRepository,
    @param:Value("\${prism.quality.window-minutes:15}") private val windowMinutes: Long,
    @param:Value("\${prism.quality.delay-seconds:300}") private val delaySeconds: Long
) {
    init {
        require(windowMinutes in 1..1440 && delaySeconds in 1..86400)
    }

    // All data remains in the database except one row per variant. No user IDs reach the report.
    @Transactional(readOnly = true)
    fun inspect(experiment: ExperimentEntity, now: LocalDateTime, pipeline: PipelineObservation): QualityReport {
        val since = now.minusMinutes(windowMinutes)
        val stage = experiment.automation?.stageAt
        val active = experiment.status == ExperimentStatus.ACTIVE && experiment.trafficAllocation > 0
        val started = if (active) changes.lastActivation(experiment.id!!) ?: experiment.startsAt ?: experiment.createdAt else now
        fun utc(time: LocalDateTime) = Timestamp.from(time.toInstant(ZoneOffset.UTC))
        val args = mapOf("key" to experiment.key, "now" to utc(now), "since" to utc(since), "stage" to utc(stage ?: now),
            "delay" to delaySeconds, "future" to utc(now.plusSeconds(delaySeconds)))
        val exposures = jdbc.query(EXPOSURES, args) { rs, _ ->
            rs.getString("variant") to ExposureSummary(rs.getLong("users"), rs.getLong("stage_users"),
                rs.getLong("recent"), rs.getTimestamp("latest")?.toInstant()?.let { LocalDateTime.ofInstant(it, ZoneOffset.UTC) },
                rs.getLong("crossed"), rs.getLong("late_count"), rs.getLong("future_count"))
        }.toMap()
        val conversions = jdbc.query(CONVERSIONS, args) { rs, _ ->
            rs.getString("variant") to ConversionSummary(rs.getLong("late_count"), rs.getLong("future_count"), rs.getLong("mismatched"))
        }.toMap()
        val failures = jdbc.query(FAILURES, args) { rs, _ ->
            rs.getString("variant") to Failures(rs.getLong("absent"), rs.getLong("conflicts"))
        }.toMap()
        val weights = experiment.variants.map { it.name to it.weight }
        val configured = weights.toMap()
        val names = configured.filterValues { it > 0 }.keys + exposures.keys + conversions.keys + failures.keys
        val rows = names.map { name ->
            val weight = configured[name] ?: 0
            val shown = exposures[name] ?: ExposureSummary()
            val converted = conversions[name] ?: ConversionSummary()
            val rejected = failures[name] ?: Failures()
            VariantQuality(name, weight, shown.users, shown.stageUsers, shown.recent, shown.last,
                rejected.missing, rejected.conflicts + converted.conflicts, shown.crossed, shown.delayed,
                converted.delayed, shown.future + converted.future,
                active && weight > 0 && started <= since && shown.recent == 0L)
        }
        fun distribution(count: (VariantQuality) -> Long): SrmResult {
            if (rows.any { it.crossed > 0 }) return SrmResult(SrmStatus.INVALID_DATA, "동일 사용자가 여러 변형에 노출되었습니다.")
            return sampleRatioMismatch(weights, rows.associate { it.variant to count(it) }, rows.sumOf(count))
        }
        val delayed = ledger.countPending(experiment.id!!, now.minusSeconds(delaySeconds).toInstant(ZoneOffset.UTC)) > 0
        return QualityReport(now, windowMinutes, delaySeconds, rows, distribution { it.users },
            stage?.let { distribution { it.stageUsers } }, pipeline.state, pipelineIssue(pipeline, now), delayed)
    }

    private fun pipelineIssue(observation: PipelineObservation, now: LocalDateTime): String? {
        if (inbox.existsByStatusAndCreatedAtLessThanEqual("PENDING", now.minusSeconds(delaySeconds)))
            return "공통 수집 대기열에 ${delaySeconds}초 이상 지연된 이벤트가 있습니다."
        if (observation.state == PipelineObservationState.NOT_CONFIGURED) return null
        val snapshot = observation.snapshot ?: return "수집 API의 상태를 확인할 수 없습니다."
        return when {
            Duration.between(snapshot.observedAt, now.toInstant(ZoneOffset.UTC)).abs() > Duration.ofSeconds(120) ->
                "수집 API의 진단 시각이 유효하지 않습니다."
            snapshot.mode == "KAFKA" && !snapshot.consumerEnabled -> "Kafka 소비자가 꺼져 있습니다."
            (snapshot.inbox.oldestPendingAgeSeconds ?: 0) >= delaySeconds -> "수집 API의 대기열 처리가 지연되고 있습니다."
            else -> null
        }
    }

    private data class ExposureSummary(val users: Long = 0, val stageUsers: Long = 0, val recent: Long = 0,
        val last: LocalDateTime? = null, val crossed: Long = 0, val delayed: Long = 0, val future: Long = 0)
    private data class ConversionSummary(val delayed: Long = 0, val future: Long = 0, val conflicts: Long = 0)
    private data class Failures(val missing: Long = 0, val conflicts: Long = 0)

    private companion object {
        // Collapse repeated views first. The window count now measures variants per user.
        const val EXPOSURES = """
            SELECT variant, COUNT(latest) AS users, MAX(latest) AS latest,
                   COUNT(CASE WHEN latest >= :stage THEN 1 END) AS stage_users,
                   COUNT(CASE WHEN latest >= :since THEN 1 END) AS recent,
                   COUNT(CASE WHEN latest IS NOT NULL AND arms > 1 THEN 1 END) AS crossed,
                   SUM(late_count) AS late_count, SUM(future_count) AS future_count
            FROM (
                SELECT variant, user_id, MAX(CASE WHEN timestamp <= :now THEN timestamp END) AS latest,
                       COUNT(MAX(CASE WHEN timestamp <= :now THEN timestamp END)) OVER (PARTITION BY user_id) AS arms,
                       COUNT(CASE WHEN received_at BETWEEN :since AND :now AND
                           TIMESTAMPDIFF(SECOND, timestamp, received_at) >= :delay THEN 1 END) AS late_count,
                       COUNT(CASE WHEN timestamp > :future THEN 1 END) AS future_count
                  FROM log_impression WHERE experiment_key = :key GROUP BY variant, user_id
            ) grouped_users GROUP BY variant"""
        const val CONVERSIONS = """
            SELECT c.variant,
                   COUNT(CASE WHEN TIMESTAMPDIFF(SECOND, c.timestamp, c.received_at) >= :delay THEN 1 END) AS late_count,
                   COUNT(CASE WHEN c.timestamp > :future THEN 1 END) AS future_count,
                   COUNT(CASE WHEN i.id IS NULL OR i.experiment_key <> c.experiment_key OR i.variant <> c.variant
                       OR i.user_id <> c.user_id THEN 1 END) AS mismatched
              FROM log_conversion c LEFT JOIN log_impression i ON i.id = c.impression_id
             WHERE c.experiment_key = :key AND c.received_at BETWEEN :since AND :now GROUP BY c.variant"""
        const val FAILURES = """
            SELECT f.variant, COUNT(CASE WHEN f.missing THEN 1 END) AS absent,
                   COUNT(CASE WHEN NOT f.missing THEN 1 END) AS conflicts
              FROM attribution_failures f LEFT JOIN event_receipts r ON r.event_id = f.event_id AND r.payload_hash = f.payload_hash
             WHERE f.experiment_key = :key AND f.detected_at BETWEEN :since AND :now AND r.event_id IS NULL
             GROUP BY f.variant"""
    }
}
