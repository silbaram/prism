package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.ExperimentNotFoundException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.infrastructure.ledger.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.Currency

data class LedgerTotals(val variant: String?, val currency: String, val purchases: Int, val refunds: Int,
                        val expected: BigDecimal, val recorded: BigDecimal, val matched: Int) {
    val difference = recorded - expected
}

data class LedgerIssue(val line: Int, val reason: String, val action: String)

data class LedgerReport(val batch: LedgerBatch, val totals: List<LedgerTotals>, val issues: List<LedgerIssue>,
                        val matched: Int, val pending: Int, val blocked: Int) {
    val canRequest = issues.isNotEmpty() && pending == 0 && blocked == 0
}

@Service
class OrderLedgerService(private val experiments: ExperimentRepository, private val batches: LedgerBatchRepository,
                         private val entries: LedgerEntryRepository, private val matcher: LedgerMatcher) {
    fun history(id: Long) = batches.findTop20ByExperimentIdOrderByIdDesc(id)

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun preview(id: Long, bytes: ByteArray, actor: String): Long {
        val now = Instant.now()
        val rows = OrderLedgerCsv.parse(bytes, now)
        val digest = OrderLedgerCsv.digest(rows)
        val experiment = experiments.findForUpdate(id) ?: throw ExperimentNotFoundException(id)
        requireValidInput(experiment.status in setOf(ExperimentStatus.ACTIVE, ExperimentStatus.PAUSED, ExperimentStatus.ENDED)) {
            "실험을 시작한 후에 원장을 대조할 수 있습니다."
        }
        batches.findByExperimentIdAndDigest(id, digest)?.let { return it.id!! }
        val batch = batches.save(LedgerBatch(experiment = experiment, digest = digest, submittedBy = actor, submittedAt = now))
        entries.saveAll(rows.map { row ->
            LedgerEntry(batch = batch, lineNumber = row.line, eventId = row.event, exposureId = row.exposure,
                occurredAt = row.occurredAt, amountMinor = row.revenue.amountMinor, currency = row.revenue.currency,
                purchaseId = row.revenue.purchaseEventId, itemCount = row.revenue.itemCount)
        })
        return batch.id!!
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun report(id: Long, batchId: Long): LedgerReport {
        val batch = requireNotNull(batches.findByIdAndExperimentId(batchId, id))
        val checks = matcher.compare(batch.experiment, entries.findAllByBatchIdOrderByLineNumber(batchId))
        val totals = checks.groupBy { it.exposure?.variant to it.row.currency }.map { (key, group) ->
            val scale = Currency.getInstance(key.second).defaultFractionDigits
            fun total(amount: (LedgerCheck) -> Long) = group.sumOf {
                if (it.row.purchaseId == null) amount(it) else -amount(it)
            }.toBigDecimal().movePointLeft(scale)
            val orders = group.count { it.row.purchaseId == null }
            LedgerTotals(key.first, key.second, orders, group.size - orders, total { it.row.amountMinor },
                total { it.recordedMinor ?: 0 }, group.count { it.result == LedgerMatch.MATCH })
        }.sortedWith(compareBy({ it.currency }, { it.variant }))
        val unresolved = checks.filter { it.result != LedgerMatch.MATCH }
        val issues = unresolved.map {
            val action = when {
                it.result == LedgerMatch.PLAN_CURRENCY -> "분석 계획의 통화와 currency 확인"
                it.result == LedgerMatch.PLAN_ITEMS -> "구매 당시 상품 수를 item_count에 입력"
                it.result.blocked -> "원본 거래와 노출 연결 확인"
                it.row.state == LedgerState.REJECTED -> "거래 ID와 원구매 확인"
                it.row.state == LedgerState.EXPIRED -> "대기 만료 · 재처리 가능"
                it.row.state == LedgerState.PENDING -> "처리 대기 · 시도 ${it.row.attempts}회"
                else -> "반영 요청 전"
            }
            LedgerIssue(it.row.lineNumber, it.result.label, action)
        }
        return LedgerReport(batch, totals, issues, checks.size - issues.size,
            unresolved.count { it.row.state == LedgerState.PENDING && !it.result.blocked }, unresolved.count { it.blocked() })
    }

    private fun LedgerCheck.blocked() = result.blocked || row.state == LedgerState.REJECTED

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun request(id: Long, batchId: Long, actor: String) {
        // Serialize new backfills with adoption and approval, always experiment before batch.
        requireNotNull(experiments.findForUpdate(id))
        val batch = requireNotNull(batches.lock(batchId, id))
        val rows = entries.findAllByBatchIdOrderByLineNumber(batchId)
        val missing = matcher.compare(batch.experiment, rows).filter { it.result != LedgerMatch.MATCH }
        if (missing.isEmpty() || missing.any { it.row.state == LedgerState.PENDING && !it.result.blocked }) return
        requireValidInput(missing.none { it.blocked() }) { "충돌이 있는 파일입니다. 원장을 확인하고 수정된 파일로 다시 대조하세요." }
        val now = Instant.now()
        batch.requestedAt = now
        batch.requestedBy = actor
        for (check in missing) {
            check.row.state = LedgerState.PENDING
            check.row.attempts = 0
            check.row.retryAt = now
        }
    }
}
