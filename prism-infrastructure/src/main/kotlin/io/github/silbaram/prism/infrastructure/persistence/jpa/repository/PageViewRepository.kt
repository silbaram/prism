package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PageViewEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

data class ExposurePageViewCoverage(val variant: String, val exposed: Long, val linked: Long)

data class PageViewWindowStats(val variant: String, val pageCount: Long, val lastAt: LocalDateTime)

private const val PAGE_VIEW_WINDOW = """
    FROM PageViewEntity p
    WHERE p.experimentKey = :experimentKey AND p.occurredAt >= :from AND p.occurredAt < :until
      AND (:variant IS NULL OR p.variant = :variant) AND (:userId IS NULL OR p.userId = :userId)
"""

interface PageViewRepository : JpaRepository<PageViewEntity, Long> {
    @Query("""
        SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExposurePageViewCoverage(
            i.variant, COUNT(DISTINCT i.userId), COUNT(DISTINCT p.userId))
        FROM ImpressionLogEntity i LEFT JOIN PageViewEntity p ON p.impressionId = i.id
            AND p.occurredAt >= :from AND p.occurredAt < :until
        WHERE i.experimentKey = :experimentKey AND i.timestamp >= :from AND i.timestamp < :until
          AND (:variant IS NULL OR i.variant = :variant) AND (:userId IS NULL OR i.userId = :userId)
        GROUP BY i.variant
    """)
    fun coverage(experimentKey: String, from: LocalDateTime, until: LocalDateTime,
                 variant: String?, userId: String?): List<ExposurePageViewCoverage>

    @Query("SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.PageViewWindowStats(" +
        "p.variant, COUNT(p), MAX(p.occurredAt)) " + PAGE_VIEW_WINDOW + " GROUP BY p.variant")
    fun windowStats(experimentKey: String, from: LocalDateTime, until: LocalDateTime,
                    variant: String?, userId: String?): List<PageViewWindowStats>

    @Query("SELECT p " + PAGE_VIEW_WINDOW + " ORDER BY p.occurredAt, p.id")
    fun readWindow(experimentKey: String, from: LocalDateTime, until: LocalDateTime,
                   variant: String?, userId: String?, limit: Pageable): List<PageViewEntity>
}
