package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentChangeEntity
import org.springframework.data.jpa.repository.JpaRepository

interface ExperimentChangeRepository : JpaRepository<ExperimentChangeEntity, Long> {
    @org.springframework.data.jpa.repository.Query("SELECT COALESCE(MAX(c.id), 0) FROM ExperimentChangeEntity c")
    fun latestRevision(): Long
    @org.springframework.data.jpa.repository.Query(
        """SELECT MIN(c.changedAt) FROM ExperimentChangeEntity c
           WHERE c.experimentId = :experimentId AND c.action IN ('UPDATE', 'END', 'SCHEDULE')
             AND c.afterSnapshot LIKE '%"status":"ENDED"%'
             AND (c.beforeSnapshot IS NULL OR c.beforeSnapshot NOT LIKE '%"status":"ENDED"%')"""
    )
    fun firstEndAt(experimentId: Long): java.time.LocalDateTime?
    @org.springframework.data.jpa.repository.Query(
        """SELECT MAX(c.changedAt) FROM ExperimentChangeEntity c WHERE c.experimentId = :experimentId
             AND c.afterSnapshot LIKE '%"status":"ACTIVE"%'
             AND (c.beforeSnapshot IS NULL OR c.beforeSnapshot NOT LIKE '%"status":"ACTIVE"%')"""
    )
    fun lastActivation(experimentId: Long): java.time.LocalDateTime?
    @org.springframework.data.jpa.repository.Query(
        """SELECT COUNT(c) > 0 FROM ExperimentChangeEntity c
           WHERE c.experimentId = :experimentId AND c.action IN ('START', 'UPDATE', 'SCHEDULE')
             AND c.afterSnapshot LIKE '%"status":"ACTIVE"%'"""
    )
    fun wasActive(experimentId: Long): Boolean
    @org.springframework.data.jpa.repository.Query(
        """SELECT c.action FROM ExperimentChangeEntity c
           WHERE c.experimentId = :experimentId AND c.action IN ('AUTO_PAUSE', 'PAUSE', 'UPDATE')
             AND c.afterSnapshot LIKE '%"status":"PAUSED"%'
             AND c.beforeSnapshot NOT LIKE '%"status":"PAUSED"%'
           ORDER BY c.id DESC LIMIT 1"""
    )
    fun lastPauseAction(experimentId: Long): String?

    fun findTop50ByExperimentIdOrderByIdDesc(experimentId: Long): List<ExperimentChangeEntity>
}
