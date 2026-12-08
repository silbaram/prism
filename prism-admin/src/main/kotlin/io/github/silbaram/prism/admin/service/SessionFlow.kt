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
    val widestStage: Int get() = stages.maxOf { it.nodes.size }
    val maxEdgeSessions: Int get() = edges.maxOf { it.sessions }
}

private data class FlowStop(
    val position: Int,
    val kind: SessionFlowKind,
    val labels: List<String>,
    val note: String? = null,
    val sourceKey: Pair<SessionAcquisition, SessionLocation>? = null
)

internal fun sessionFlow(sessions: List<ObservedSession>): SessionFlow {
    val routes = sessions.groupBy(::flowStops).entries.sortedByDescending { it.value.size }.take(VISIBLE_PATHS)
    val counts = linkedMapOf<FlowStop, Int>()
    val recentByStop = mutableMapOf<FlowStop, MutableList<ObservedSession>>()
    val transitions = linkedMapOf<Pair<FlowStop, FlowStop>, Int>()
    for ((stops, visits) in routes) {
        val recent = recentVisits(visits)
        for (stop in stops) {
            counts.merge(stop, visits.size, Int::plus)
            recentByStop.getOrPut(stop, ::mutableListOf).addAll(recent)
        }
        for (edge in stops.zipWithNext()) transitions.merge(edge, visits.size, Int::plus)
    }
    val nodes = counts.entries.withIndex().associate { (id, entry) ->
        val (stop, count) = entry
        stop to SessionFlowNode(id, stop.kind, stop.labels, stop.note, count, recentVisits(recentByStop.getValue(stop)))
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
