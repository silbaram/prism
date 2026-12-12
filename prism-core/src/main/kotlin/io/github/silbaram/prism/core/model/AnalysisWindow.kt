package io.github.silbaram.prism.core.model

import java.time.LocalDateTime
import java.time.ZoneOffset

/** Locked at experiment start. All times are UTC and windows are relative to the first exposure. */
data class AnalysisWindow(
    val experimentId: Long,
    val outcomeHours: Int,
    val latenessHours: Int,
    val createdAt: LocalDateTime
) {
    fun outcomeEnd(exposedAt: LocalDateTime): LocalDateTime = exposedAt.plusHours(outcomeHours.toLong())

    fun maturity(outcomeEnd: LocalDateTime): LocalDateTime = outcomeEnd.plusHours(latenessHours.toLong()).also {
        require(it.toEpochSecond(ZoneOffset.UTC) <= Int.MAX_VALUE) {
            "Analysis observation window exceeds MySQL timestamp range"
        }
    }
}
