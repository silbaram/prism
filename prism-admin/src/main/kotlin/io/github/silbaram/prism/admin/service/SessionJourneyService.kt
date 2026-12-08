package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.requireValidInput as require
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PageViewEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.PageViewRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime

private const val INACTIVITY_MINUTES = 30L
private const val MAX_PAGE_VIEWS = 10_000
private const val PATTERN_DEPTH = 8

data class SessionJourneyQuery(
    val from: LocalDateTime,
    val until: LocalDateTime,
    val variant: String? = null,
    val userId: String? = null,
    val source: String? = null,
    val exitPath: String? = null
) {
    fun validate() {
        validateJourneyPeriod(from, until)
        require(Duration.between(from, until) <= Duration.ofDays(30)) { "세션 분석의 조회 기간은 최대 30일입니다." }
        validateJourneyIdentity(variant)
        validateJourneyIdentity(userId)
        require(source == null || (source.isNotBlank() && source.length <= 253)) { "유입 출처를 253자 이내로 입력하세요." }
        require(exitPath == null || (exitPath.startsWith('/') && exitPath.length <= 512)) { "마지막 페이지 경로를 확인하세요." }
    }
}

data class SessionSource(
    val utmSource: String?,
    val utmMedium: String?,
    val utmCampaign: String?,
    val referrerHost: String?
) {
    val acquisition: SessionAcquisition get() = SessionAcquisition(utmSource ?: referrerHost, utmMedium, utmCampaign)

    fun matches(value: String): Boolean = value == utmSource || value.equals(referrerHost, ignoreCase = true)
}

data class SessionAcquisition(val channel: String?, val medium: String?, val campaign: String?) {
    val label: String get() = listOfNotNull(channel, medium?.let { "매체 $it" }, campaign?.let { "캠페인 $it" })
        .joinToString(" · ").ifEmpty { "출처 미확인" }
}

data class SessionStep(val occurredAt: LocalDateTime, val paths: List<String>) {
    val simultaneous: Boolean get() = paths.size > 1
}

data class SessionLocation(val paths: List<String>) {
    val ambiguous: Boolean get() = paths.size > 1
    val label: String get() = paths.joinToString(" + ")
}

data class ObservedSession(
    val id: Long,
    val variant: String,
    val userId: String,
    val source: SessionSource,
    val entry: SessionLocation,
    val ended: Boolean,
    val steps: List<SessionStep>
) {
    val firstAt: LocalDateTime get() = steps.first().occurredAt
    val lastAt: LocalDateTime get() = steps.last().occurredAt
    val last: SessionLocation get() = SessionLocation(steps.last().paths.distinct())
    val exitPath: String? get() = last.paths.singleOrNull().takeIf { ended }
    val observedSeconds: Long get() = Duration.between(firstAt, lastAt).seconds
    val pageCount: Int get() = steps.sumOf { it.paths.size }
    val morePageViews: Boolean get() = pageCount > 40
    val timeline: List<SessionStep> get() = buildList {
        var remaining = 40
        for (step in steps) {
            if (remaining == 0) break
            add(if (step.paths.size <= remaining) step else step.copy(paths = step.paths.take(remaining)))
            remaining -= minOf(step.paths.size, remaining)
        }
    }
}

data class SessionDimension(val label: String, val sessions: Int)
data class SessionBreakdown(val title: String, val items: List<SessionDimension>)

data class SessionPath(
    val stops: List<List<String>>,
    val entry: SessionLocation,
    val last: SessionLocation,
    val ended: Boolean,
    val truncated: Boolean
)

data class SessionPattern(val path: SessionPath, val sessions: Int, val sharePercent: Double)

data class SessionVariantReport(
    val variant: String,
    val sessions: Int,
    val users: Int,
    val ended: Int,
    val breakdowns: List<SessionBreakdown>,
    val patterns: List<SessionPattern>,
    val flow: SessionFlow
) {
    val observing: Int get() = sessions - ended
}

data class SessionJourneyReport(
    val variants: List<SessionVariantReport>,
    val recent: List<ObservedSession>
) {
    private val flowColumns: List<Int> = variants.flatMap { group -> group.flow.stages.map(SessionFlowStage::position) }.distinct().sorted()
    val flowColumnCount: Int get() = flowColumns.size
    val recentCount: Int get() = recent.size
    val maxFlowSessions: Int get() = variants.maxOfOrNull { it.flow.maxEdgeSessions } ?: 1

    fun flowColumn(position: Int): Int = flowColumns.indexOf(position) + 1
}

@Service
class SessionJourneyService(private val pageViews: PageViewRepository) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun report(experimentKey: String, query: SessionJourneyQuery): SessionJourneyReport {
        query.validate()
        // The lookback distinguishes a session that began before the selected period from a new visit.
        val rows = pageViews.readWindow(experimentKey, query.from.minusMinutes(INACTIVITY_MINUTES), query.until,
            query.variant, query.userId, PageRequest.of(0, MAX_PAGE_VIEWS + 1))
        require(rows.size <= MAX_PAGE_VIEWS) { "페이지뷰가 10,000건을 넘었습니다. 기간을 줄이거나 사용자 ID를 지정하세요." }

        val sessions = rows.groupBy { Triple(it.variant, it.userId, it.sessionId) }.values
            .flatMap { split(it, query) }
            .filter { (query.source == null || it.source.matches(query.source)) &&
                (query.exitPath == null || it.exitPath == query.exitPath) }
        val groups = sessions.groupBy(ObservedSession::variant).toSortedMap().map { (variant, cohort) ->
            val ended = cohort.filter(ObservedSession::ended)
            val patterns = cohort.groupingBy { session ->
                SessionPath(session.steps.take(PATTERN_DEPTH).map(SessionStep::paths), session.entry, session.last,
                    session.ended, session.steps.size > PATTERN_DEPTH)
            }.eachCount().entries.sortedByDescending { it.value }.take(10).map { (path, count) ->
                SessionPattern(path, count, count.toDouble() * 100 / cohort.size)
            }
            val breakdowns = listOf(
                SessionBreakdown("유입 출처", top(cohort.map { it.source.acquisition }, SessionAcquisition::label)),
                SessionBreakdown("진입 페이지", top(cohort.map(ObservedSession::entry)) {
                    if (it.ambiguous) "진입 후보 · ${it.label}" else it.label
                }),
                SessionBreakdown("종료 추정 페이지", top(ended.map(ObservedSession::last)) {
                    if (it.ambiguous) "종료 후보 · ${it.label}" else it.label
                })
            )
            SessionVariantReport(variant, cohort.size, cohort.map(ObservedSession::userId).toSet().size,
                ended.size, breakdowns, patterns, sessionFlow(cohort))
        }
        return SessionJourneyReport(groups, sessions.sortedByDescending(ObservedSession::lastAt).take(20))
    }

    private fun split(rows: List<PageViewEntity>, query: SessionJourneyQuery): List<ObservedSession> = buildList {
        var start = 0
        for (end in 1..rows.size) {
            val last = rows[end - 1]
            if (end < rows.size && rows[end].occurredAt < last.occurredAt.plusMinutes(INACTIVITY_MINUTES)) continue
            val first = rows[start]
            if (first.occurredAt >= query.from) {
                val groups = rows.subList(start, end).groupBy(PageViewEntity::occurredAt)
                val source = SessionSource(
                    firstContext(groups.values, PageViewEntity::utmSource), firstContext(groups.values, PageViewEntity::utmMedium),
                    firstContext(groups.values, PageViewEntity::utmCampaign), firstContext(groups.values, PageViewEntity::referrerHost)
                )
                val steps = groups.map { (time, pages) -> SessionStep(time, pages.map(PageViewEntity::path).sorted()) }
                val entry = firstContext(groups.values, PageViewEntity::entryPath)?.let { listOf(it) }
                    ?: steps.first().paths.distinct()
                add(ObservedSession(requireNotNull(first.id), first.variant, first.userId, source, SessionLocation(entry),
                    last.occurredAt.plusMinutes(INACTIVITY_MINUTES) <= query.until, steps))
            }
            start = end
        }
    }

    private fun firstContext(groups: Collection<List<PageViewEntity>>, field: (PageViewEntity) -> String?): String? =
        groups.asSequence().map { it.mapNotNull(field).distinct() }.firstOrNull { it.isNotEmpty() }?.singleOrNull()

    private fun <T> top(values: List<T>, label: (T) -> String): List<SessionDimension> =
        values.groupingBy { it }.eachCount().map { (value, count) -> SessionDimension(label(value), count) }
            .sortedWith(compareByDescending<SessionDimension> { it.sessions }.thenBy { it.label }).take(8)
}
