package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.PageViewEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDateTime

interface PageViewRepository : JpaRepository<PageViewEntity, Long> {
    @Query("""
        SELECT p FROM PageViewEntity p
        WHERE p.experimentKey = :experimentKey AND p.occurredAt >= :from AND p.occurredAt < :until
          AND (:variant IS NULL OR p.variant = :variant) AND (:userId IS NULL OR p.userId = :userId)
        ORDER BY p.occurredAt, p.id
    """)
    fun readWindow(experimentKey: String, from: LocalDateTime, until: LocalDateTime,
                   variant: String?, userId: String?, limit: Pageable): List<PageViewEntity>
}
