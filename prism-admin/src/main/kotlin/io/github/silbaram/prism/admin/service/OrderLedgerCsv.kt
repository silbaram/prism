package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.AdminValidationException
import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.common.rest.dto.event.Revenue
import io.github.silbaram.prism.common.rest.dto.event.isValidEventTime
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

internal data class LedgerInput(val line: Int, val event: String, val exposure: String,
                                val occurredAt: Instant, val revenue: Revenue)

internal object OrderLedgerCsv {
    const val HEADER = "event_id,exposure_event_id,occurred_at,amount_minor,currency,item_count,purchase_event_id"
    const val LIMIT = 256 * 1024

    private val utcTimestamp = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\.[0-9]{1,6})?Z""")
    private val digits = Regex("[0-9]+")

    // Fields are canonical UUIDs, UTC, integers and currency codes. No free text or embedded delimiters.
    private fun fields(line: String) = line.split(',', limit = 8).map { it.removeSurrounding("\"") }

    fun parse(bytes: ByteArray, now: Instant): List<LedgerInput> {
        requireValidInput(bytes.size in 1..LIMIT) { "비어 있지 않은 256KB 이하의 CSV 파일을 선택하세요." }
        val text = try { bytes.decodeToString(throwOnInvalidSequence = true) }
            catch (_: java.nio.charset.CharacterCodingException) { throw AdminValidationException("UTF-8 CSV를 사용하세요.") }
        val lines = text.removePrefix("\uFEFF").removeSuffix("\n").removeSuffix("\r").lineSequence().take(1002).toList()
        requireValidInput(fields(lines.first()) == HEADER.split(',')) {
            "헤더가 양식과 다릅니다. 개인정보와 추가 열을 제거하고 열 순서를 확인하세요."
        }
        requireValidInput(lines.size in 2..1001) { "헤더 다음에 거래를 1~1,000건 입력하세요." }
        val seen = mutableSetOf<String>()
        fun uuid(value: String) = value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
        val rows = lines.drop(1).mapIndexed { index, line ->
            val number = index + 2
            fun valid(ok: Boolean, label: String) = requireValidInput(ok) { "${number}행 · $label" }
            val cells = fields(line)
            valid(cells.size == 7, "열 개수가 다릅니다.")
            val event = cells[0]
            val exposure = cells[1]
            val purchase = cells[6].ifEmpty { null }
            valid(uuid(event) && uuid(exposure) && (purchase == null || uuid(purchase)), "UUID 형식을 확인하세요.")
            valid(event != exposure && purchase != exposure && purchase != event, "거래·노출·원구매 ID가 겹칩니다.")
            valid(seen.add(event), "파일 안에 중복 거래가 있습니다.")
            val time = runCatching { Instant.parse(cells[2]) }.getOrNull()
            valid(time != null && utcTimestamp.matches(cells[2]) && isValidEventTime(time) &&
                time <= now, "발생 시각은 현재까지의 UTC(Z)이며 소수점 이하 최대 6자리입니다.")
            val money = Revenue(cells[3].toLongOrNull() ?: 0, cells[4], purchase,
                if (cells[5].isEmpty()) null else cells[5].toIntOrNull() ?: 0)
            valid(digits.matches(cells[3]) && (cells[5].isEmpty() || digits.matches(cells[5])) &&
                runCatching { money.validate() }.isSuccess, "금액·통화·상품 수를 확인하세요. 환불은 상품 수를 비워 두세요.")
            LedgerInput(number, event, exposure, requireNotNull(time), money)
        }
        val byId = rows.associateBy { it.event }
        val exposureIds = rows.map { it.exposure }.toSet()
        for (row in rows) {
            requireValidInput(row.revenue.purchaseEventId !in exposureIds) { "${row.line}행 · 원구매 ID가 파일의 노출 ID와 겹칩니다." }
            requireValidInput(row.exposure !in byId) { "${row.line}행 · 노출 ID가 파일의 거래 ID와 겹칩니다." }
            val original = byId[row.revenue.purchaseEventId] ?: continue
            requireValidInput(original.revenue.purchaseEventId == null && original.exposure == row.exposure &&
                original.occurredAt <= row.occurredAt && original.revenue.currency == row.revenue.currency) {
                "${row.line}행 · 환불의 원구매, 노출, 통화와 시각을 확인하세요."
            }
        }
        rows.groupBy { it.revenue.purchaseEventId }.forEach { (id, refunds) ->
            val original = byId[id] ?: return@forEach
            requireValidInput(refunds.sumOf { it.revenue.amountMinor } <= original.revenue.amountMinor) {
                "${original.line}행 · 환불 합계가 구매액을 초과합니다."
            }
        }
        return rows
    }

    fun digest(rows: List<LedgerInput>): String {
        val canonical = rows.joinToString("\n") { row ->
            with(row.revenue) {
                "${row.event},${row.exposure},${row.occurredAt},$amountMinor,$currency,$itemCount,$purchaseEventId"
            }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()))
    }
}
