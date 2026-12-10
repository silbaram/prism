package io.github.silbaram.prism.admin.service

private const val VISIBLE_STEPS = 3
private const val VISIBLE_PATHS = 5
private const val NODE_VISIT_LIMIT = 5

enum class SessionFlowKind { SOURCE, PAGE, MORE, ENDED, EXIT_CANDIDATES, OBSERVING }

data class SessionFlowNode(
    val id: Int,
    val kind: SessionFlowKind,
    val labels: List<String>,
    val note: String?,
    val sessions: Int,
    val shownSessions: Int,
    val recentVisits: List<ObservedSession>
) {
    val visibleLabels: List<String> get() = labels.take(3)
    val hiddenLabels: Int get() = (labels.size - 3).coerceAtLeast(0)
    val summary: String get() = (visibleLabels + listOfNotNull(note)).joinToString(" · ") +
        if (hiddenLabels > 0) " 외 ${hiddenLabels}개" else ""
    val visitIds: String get() = recentVisits.joinToString(",") { it.id.toString() }
}

data class SessionFlowStage(val position: Int, val title: String, val nodes: List<SessionFlowNode>)
data class SessionFlowEdge(val from: SessionFlowNode, val to: SessionFlowNode, val sessions: Int)

data class SessionFlow(
    val stages: List<SessionFlowStage>,
    val edges: List<SessionFlowEdge>,
    val shownSessions: Int,
    val recentVisits: List<ObservedSession>
) {
    val widestStage: Int get() = stages.maxOfOrNull { it.nodes.size } ?: 0
    val maxEdgeSessions: Int get() = edges.maxOfOrNull { it.sessions } ?: 1
}

private data class FlowStop(
    val position: Int,
    val kind: SessionFlowKind,
    val labels: List<String>,
    val note: String? = null,
    val sourceKey: Pair<SessionAcquisition, SessionLocation>? = null
)

data class TransitionRate(val variant: String, val moved: Int, val reached: Int, val recentVisits: List<ObservedSession>) {
    val visitIds: String get() = recentVisits.joinToString(",") { it.id.toString() }
    val percent: Double? get() = if (reached > 0) 100.0 * moved / reached else null
}

data class FlowComparison(val edge: SessionFlowEdge, val rates: List<TransitionRate>, val reference: String?) {
    private val referencePercent = rates.firstOrNull { it.variant == reference }?.percent
    fun difference(rate: TransitionRate): Double? {
        val percent = rate.percent ?: return null
        return referencePercent?.let { percent - it }
    }
}

private class VisitTally {
    var count = 0
    var samples = emptyList<ObservedSession>()

    fun add(size: Int, recent: List<ObservedSession>) {
        count += size
        samples = recentVisits(samples + recent)
    }
}

private class TransitionCounts {
    val reached = mutableMapOf<Int, VisitTally>()
    val moved = mutableMapOf<Pair<Int, Int>, VisitTally>()
}

internal class ComparedSessionFlows(cohorts: Map<String, List<ObservedSession>>, reference: String?) {
    val flows: Map<String, SessionFlow>
    val comparisons: List<FlowComparison>

    init {
        // Stage and full path identity are shared across panels, even if a route falls outside a panel's top five.
        val stopIds = mutableMapOf<FlowStop, Int>()
        val totals = cohorts.keys.associateWith { TransitionCounts() }
        flows = cohorts.mapValues { (variant, visits) ->
            val routes = visits.groupBy(::flowStops)
            val counts = totals.getValue(variant)
            for ((stops, sessions) in routes) {
                val ids = stops.map { stop -> stopIds.getOrPut(stop) { stopIds.size } }
                val recent = recentVisits(sessions)
                for (id in ids) counts.reached.getOrPut(id, ::VisitTally).add(sessions.size, recent)
                for (edge in ids.zipWithNext()) counts.moved.getOrPut(edge, ::VisitTally).add(sessions.size, recent)
            }
            visibleFlow(routes.entries.sortedByDescending { it.value.size }.take(VISIBLE_PATHS), stopIds, counts)
        }
        comparisons = flows.values.flatMap { it.edges }.distinctBy { it.from.id to it.to.id }.map { edge ->
            val key = edge.from.id to edge.to.id
            val rates = totals.map { (variant, counts) ->
                val moved = counts.moved[key]
                TransitionRate(variant, moved?.count ?: 0, counts.reached[edge.from.id]?.count ?: 0, moved?.samples.orEmpty())
            }
            FlowComparison(edge, rates, reference)
        }
    }
}

private fun visibleFlow(
    routes: List<Map.Entry<List<FlowStop>, List<ObservedSession>>>,
    stopIds: Map<FlowStop, Int>,
    totals: TransitionCounts
): SessionFlow {
    val counts = linkedMapOf<FlowStop, Int>()
    val transitions = linkedMapOf<Pair<FlowStop, FlowStop>, Int>()
    for ((stops, visits) in routes) {
        for (stop in stops) {
            counts.merge(stop, visits.size, Int::plus)
        }
        for (edge in stops.zipWithNext()) transitions.merge(edge, visits.size, Int::plus)
    }
    val nodes = counts.entries.associate { (stop, count) ->
        val id = stopIds.getValue(stop)
        val all = totals.reached.getValue(id)
        stop to SessionFlowNode(id, stop.kind, stop.labels, stop.note, all.count, count, all.samples)
    }
    val stages = nodes.keys.groupBy(FlowStop::position).toSortedMap().map { (position, stops) ->
        val title = when (position) {
            0 -> "유입"
            1 -> "첫 관측 페이지"
            VISIBLE_STEPS + 1 -> "추가 이동"
            VISIBLE_STEPS + 2 -> "세션 상태"
            else -> "다음 관측 ${position - 1}"
        }
        SessionFlowStage(position, title, stops.map(nodes::getValue)
            .sortedWith(compareByDescending<SessionFlowNode> { it.sessions }.thenBy { it.summary }))
    }
    val edges = transitions.map { (edge, count) -> SessionFlowEdge(nodes.getValue(edge.first), nodes.getValue(edge.second), count) }
    val visits = nodes.values.flatMap(SessionFlowNode::recentVisits).distinctBy(ObservedSession::id)
    return SessionFlow(stages, edges, routes.sumOf { it.value.size }, visits)
}

private fun recentVisits(visits: List<ObservedSession>): List<ObservedSession> =
    visits.sortedWith(compareByDescending(ObservedSession::lastAt).thenByDescending(ObservedSession::id)).take(NODE_VISIT_LIMIT)

private fun flowStops(visit: ObservedSession): List<FlowStop> = buildList {
    val entryLabel = if (visit.entry.ambiguous) "진입 후보" else "진입"
    val extraEntries = (visit.entry.paths.size - 3).coerceAtLeast(0)
    val entry = visit.entry.paths.take(3).joinToString(" + ") + if (extraEntries > 0) " 외 ${extraEntries}개" else ""
    val acquisition = visit.source.acquisition
    add(FlowStop(0, SessionFlowKind.SOURCE, listOf(acquisition.label), "$entryLabel $entry", acquisition to visit.entry))
    visit.steps.take(VISIBLE_STEPS).forEachIndexed { index, step ->
        add(FlowStop(index + 1, SessionFlowKind.PAGE, step.paths, "동일 시각".takeIf { step.simultaneous }))
    }
    if (visit.steps.size > VISIBLE_STEPS) {
        add(FlowStop(VISIBLE_STEPS + 1, SessionFlowKind.MORE, listOf("이후 이동 있음")))
    }
    val last = visit.last
    val (kind, note) = when {
        !visit.ended -> SessionFlowKind.OBSERVING to "관측 중"
        last.ambiguous -> SessionFlowKind.EXIT_CANDIDATES to "종료 후보"
        else -> SessionFlowKind.ENDED to "종료 추정"
    }
    add(FlowStop(VISIBLE_STEPS + 2, kind, last.paths, note))
}
