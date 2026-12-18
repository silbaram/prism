package io.github.silbaram.prism.admin.service

internal enum class ExplanationVerdict(val label: String, val status: ComparisonStatus) {
    HOLD("판단 보류", ComparisonStatus.BLOCKED),
    SAMPLE("표본 부족", ComparisonStatus.INSUFFICIENT_DATA),
    WAIT("관측 조건 미충족", ComparisonStatus.INSUFFICIENT_DATA),
    RUNNING("실험 종료 대기", ComparisonStatus.NOT_ENDED)
}

internal data class ExplanationFinding(val decision: ExplanationVerdict, val reason: String, val check: ExplanationCheck)

/** Ordered by the action the operator should take first. The model cannot remove these findings. */
internal fun ResultEvidence.diagnostics(): List<ExplanationFinding> = buildList {
    fun hold(reason: String, check: ExplanationCheck) {
        add(ExplanationFinding(ExplanationVerdict.HOLD, reason, check))
    }
    fun insufficient(reason: String) {
        add(ExplanationFinding(ExplanationVerdict.SAMPLE, reason, ExplanationCheck.SAMPLE_SIZE))
    }
    fun waitFor(reason: String) {
        add(ExplanationFinding(ExplanationVerdict.WAIT, reason, ExplanationCheck.SAMPLE_WINDOW))
    }

    val allocation = listOfNotNull(stats.srm, quality.srm, metric?.srm).distinctBy { it.status }
    for (test in allocation) {
        when (test.status) {
            SrmStatus.MISMATCH -> hold(test.message, ExplanationCheck.ALLOCATION)
            SrmStatus.INVALID_DATA -> hold(test.message, ExplanationCheck.EXPOSURE_INTEGRITY)
            else -> Unit
        }
    }
    quality.stageSrm?.let {
        if (it.status in setOf(SrmStatus.MISMATCH, SrmStatus.INVALID_DATA))
            hold("현재 배포 단계 · ${it.message}", ExplanationCheck.ALLOCATION)
    }
    quality.pipelineIssue?.let { hold(it, ExplanationCheck.COLLECTION) }
    if (ledgerPending > 0) hold("주문·환불 원장 ${ledgerPending}건이 반영 대기 중입니다.", ExplanationCheck.LEDGER)
    if (invalid > 0) hold("무효 관측 ${invalid}명이 있습니다. 지연 이벤트와 귀속을 확인하세요.", ExplanationCheck.ANALYSIS_PLAN)
    if (enrollmentMismatch) hold("변형별 노출과 분석 등록 인원이 다릅니다.", ExplanationCheck.EXPOSURE_INTEGRITY)
    if (exposureAfterEnd) hold("실험 종료 시각과 종료 이후 노출을 확인하세요.", ExplanationCheck.ANALYSIS_PLAN)
    if (guardrailAlert) hold("해소되지 않은 가드레일 경보가 있습니다.", ExplanationCheck.GUARDRAILS)
    for (finding in guardrailFindings) {
        val reason = "가드레일 · ${finding.variant} · ${finding.message}"
        if (finding.insufficient) add(ExplanationFinding(ExplanationVerdict.SAMPLE, reason, ExplanationCheck.GUARDRAILS))
        else hold(reason, ExplanationCheck.GUARDRAILS)
    }
    for (row in quality.rows.filter { it.findings.isNotEmpty() }) {
        hold("${row.variant} · ${row.findings.joinToString()}", ExplanationCheck.COLLECTION)
    }

    allocation.firstOrNull { it.status == SrmStatus.INSUFFICIENT_DATA }?.let { insufficient(it.message) }
    if (quality.stageSrm?.status == SrmStatus.INSUFFICIENT_DATA)
        insufficient("현재 배포 단계의 배정 검사에 필요한 표본이 부족합니다.")
    progress?.let {
        val short = it.rows.filterNot { row -> row.reached }
        if (short.isNotEmpty()) insufficient("목표 표본 미달 · " + short.joinToString { row ->
            "${row.variant} ${row.completed}/${row.target}명 (${row.target - row.completed}명 부족)"
        })
        if (!it.minimumDaysReached) waitFor("최소 운영 기간 ${it.design.minimumDays}일을 충족하지 못했습니다.")
    }
    if (pending > 0) waitFor("관측 또는 수집이 끝나지 않은 사용자가 ${pending}명입니다.")

    val comparison = progress?.comparison ?: stats.comparison
    val running = if (metric == null) comparison.status == ComparisonStatus.NOT_ENDED else !ended
    if (running && metric == null && isEmpty()) {
        conversionSampleIssue(stats.stats)?.let {
            if (it.status == ComparisonStatus.BLOCKED) hold(it.message, ExplanationCheck.EXPOSURE_INTEGRITY)
            else insufficient(it.message)
        }
    }
    if (running)
        add(ExplanationFinding(ExplanationVerdict.RUNNING, "실험이 끝난 뒤 최종 비교를 확인하세요.", ExplanationCheck.SAMPLE_WINDOW))
    if (metric != null) {
        if (ended && pending == 0L && invalid == 0L && allocation.all { it.status == SrmStatus.PASS }) {
            val missing = metric.metricResults.filter { it.variant != plan?.controlVariant && it.interval == null }
            if (missing.isNotEmpty() || !metric.available) {
                val reason = when {
                    metric.metricResults.any { it.mean == null } -> "관측값이 없거나 분모가 0인 변형이 있습니다."
                    else -> "차이의 신뢰구간을 계산할 수 없습니다. ${metric.message}"
                }
                hold(reason, ExplanationCheck.ANALYSIS_PLAN)
            }
        }
    } else if (none { it.decision == ExplanationVerdict.HOLD } && stats.srm.status == SrmStatus.PASS) {
        when (comparison.status) {
            ComparisonStatus.BLOCKED -> hold(comparison.message, ExplanationCheck.ANALYSIS_PLAN)
            ComparisonStatus.INSUFFICIENT_DATA -> if (isEmpty()) insufficient(comparison.message)
            else -> Unit
        }
    }
}.sortedBy { it.decision.ordinal }
