package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ConversionLogEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ImpressionLogEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Repository
import java.time.LocalDateTime

@Repository
interface ImpressionLogRepository : JpaRepository<ImpressionLogEntity, Long> {
    @Query("SELECT i.experimentKey, COUNT(DISTINCT i.userId) FROM ImpressionLogEntity i " +
        "WHERE i.experimentKey IN :keys GROUP BY i.experimentKey")
    fun exposureTotals(keys: Collection<String>): List<Array<Any>>

    fun existsByExperimentKey(experimentKey: String): Boolean
    @Query("SELECT COUNT(DISTINCT i.userId) FROM ImpressionLogEntity i WHERE i.experimentKey = :experimentKey")
    fun countExposedUsers(experimentKey: String): Long
    fun findByEventId(eventId: String): ImpressionLogEntity?
    @Query("SELECT i.variant, COUNT(DISTINCT i.userId) FROM ImpressionLogEntity i WHERE i.experimentKey = :experimentKey GROUP BY i.variant")
    fun countImpressionsByVariant(experimentKey: String): List<Array<Any>>

    // Database insertion order is independent of API server clocks.
    fun findFirstByUserIdAndExperimentKeyOrderByIdDesc(userId: String, experimentKey: String): ImpressionLogEntity?

    // Buffered batches can arrive out of order. Event ID breaks timestamp ties independently of arrival order.
    fun findFirstByUserIdAndExperimentKeyOrderByTimestampDescEventIdDescIdDesc(userId: String, experimentKey: String): ImpressionLogEntity?
}

// Check the linked exposure by primary key, including identity and variant despite clock skew.
internal const val ATTRIBUTED_CONVERSION = """
    EXISTS (
        SELECT i.id FROM ImpressionLogEntity i
        WHERE i.experimentKey = c.experimentKey AND i.variant = c.variant
          AND i.userId = c.userId
          AND i.id = c.impressionId)
"""
private const val ELIGIBLE_CONVERSION = "c.experimentKey = :experimentKey AND " + ATTRIBUTED_CONVERSION

private const val OBSERVATION_CONVERSIONS = """
    FROM AnalysisObservationEntity o JOIN ConversionLogEntity c ON c.userId = o.userId AND c.variant = o.variant
    WHERE o.id IN :ids AND c.eventName = :eventName AND c.timestamp >= o.exposedAt
      AND c.timestamp < o.outcomeEndsAt AND """ + ELIGIBLE_CONVERSION

interface WindowTotals {
    val observationId: String
    val gross: java.math.BigDecimal?
    val orders: Long
    val priced: Long
}

interface WindowRefunds {
    val observationId: String
    val refunded: java.math.BigDecimal
}

@Repository
interface ConversionLogRepository : JpaRepository<ConversionLogEntity, Long> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM ConversionLogEntity c WHERE c.eventId = :eventId")
    fun lockPurchase(eventId: String): ConversionLogEntity?

    @Query("SELECT DISTINCT c.eventName FROM ConversionLogEntity c WHERE " + ATTRIBUTED_CONVERSION +
        " AND c.eventName LIKE :pattern ESCAPE '!' ORDER BY c.eventName")
    fun findEventNames(pattern: String, pageable: Pageable): List<String>

    @Query("SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.EventObservationRow(" +
        "c.eventName, COUNT(c), COUNT(DISTINCT c.experimentKey), MAX(c.timestamp)) FROM ConversionLogEntity c WHERE " +
        ATTRIBUTED_CONVERSION + " AND c.eventName IN :names GROUP BY c.eventName")
    fun observeEventNames(names: Collection<String>): List<EventObservationRow>

    @Query("SELECT MAX(c.timestamp) FROM ConversionLogEntity c WHERE c.eventName = :eventName AND c.timestamp <= :asOf AND " +
        ATTRIBUTED_CONVERSION)
    fun lastAttributedEventAt(eventName: String, asOf: LocalDateTime): LocalDateTime?

    @Query("SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.EventMetricRow(" +
        "c.eventName, c.variant, COUNT(DISTINCT c.userId), COUNT(c), MAX(c.timestamp)) FROM ConversionLogEntity c WHERE " +
        ELIGIBLE_CONVERSION + " AND (:eventName IS NULL OR c.eventName = :eventName) GROUP BY c.eventName, c.variant ORDER BY c.eventName, c.variant")
    fun eventMetrics(experimentKey: String, eventName: String?): List<EventMetricRow>

    // Both arms see the same database snapshot, including a concurrently arriving exposure and its event.
    @Query("SELECT i.variant AS variant, cast(null as String) AS eventName, COUNT(DISTINCT i.userId) AS users " +
        "FROM ImpressionLogEntity i WHERE i.experimentKey = :experimentKey GROUP BY i.variant UNION ALL " +
        "SELECT c.variant AS variant, c.eventName AS eventName, COUNT(DISTINCT c.userId) AS users FROM ConversionLogEntity c WHERE " +
        ELIGIBLE_CONVERSION + " AND c.eventName IN :names GROUP BY c.variant, c.eventName")
    fun guardrailUsers(experimentKey: String, names: Collection<String>): List<GuardrailUsers>

    // Read projections with a keyset cursor: never retain every user's event history in memory.
    @Query("SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.FunnelEventRow(" +
        "c.id, c.userId, c.variant, c.eventName, c.timestamp) FROM ConversionLogEntity c WHERE " + ELIGIBLE_CONVERSION +
        " AND c.eventName IN :eventNames AND c.timestamp >= :from AND c.timestamp < :until" +
        " AND (:userId IS NULL OR c.userId = :userId) AND (:variant IS NULL OR c.variant = :variant)" +
        " AND (:afterUser IS NULL OR c.userId > :afterUser)" +
        " AND (:afterId = 0 OR c.userId > :afterUserId" +
        " OR (c.userId = :afterUserId AND c.variant > :afterVariant)" +
        " OR (c.userId = :afterUserId AND c.variant = :afterVariant AND c.timestamp > :afterTimestamp)" +
        " OR (c.userId = :afterUserId AND c.variant = :afterVariant AND c.timestamp = :afterTimestamp AND c.id > :afterId))" +
        " ORDER BY c.userId, c.variant, c.timestamp, c.id")
    fun findFunnelEvents(experimentKey: String, eventNames: List<String>, from: LocalDateTime, until: LocalDateTime,
                        afterUserId: String, afterVariant: String, afterTimestamp: LocalDateTime, afterId: Long,
                        pageable: Pageable, userId: String? = null, variant: String? = null,
                        afterUser: String? = null): List<FunnelEventRow>

    @Query("SELECT new io.github.silbaram.prism.infrastructure.persistence.jpa.repository.JourneyPatternEventRow(" +
        "c.id, c.userId, c.variant, c.eventName, c.timestamp, " +
        "CASE WHEN :afterUser IS NULL OR c.userId > :afterUser THEN true ELSE false END) FROM ConversionLogEntity c WHERE " + ELIGIBLE_CONVERSION +
        " AND c.timestamp >= :from AND c.timestamp < :until AND (:variant IS NULL OR c.variant = :variant)" +
        " AND (:afterId = 0 OR c.userId > :afterUserId" +
        " OR (c.userId = :afterUserId AND c.variant > :afterVariant)" +
        " OR (c.userId = :afterUserId AND c.variant = :afterVariant AND c.timestamp > :afterTimestamp)" +
        " OR (c.userId = :afterUserId AND c.variant = :afterVariant AND c.timestamp = :afterTimestamp AND c.id > :afterId))" +
        " ORDER BY c.userId, c.variant, c.timestamp, c.id")
    fun findJourneyPatternEvents(experimentKey: String, from: LocalDateTime, until: LocalDateTime, variant: String?,
        afterUserId: String, afterVariant: String, afterTimestamp: LocalDateTime, afterId: Long,
        pageable: Pageable, afterUser: String? = null): List<JourneyPatternEventRow>

    @Query("""SELECT o.id AS observationId, COUNT(c) AS orders,
              SUM(CAST(c.amountMinor AS bigdecimal)) AS gross,
              COUNT(CASE WHEN c.currency = :currency AND c.amountMinor IS NOT NULL THEN 1 END) AS priced
            """ + OBSERVATION_CONVERSIONS + """
            AND c.timestamp >= timestampadd(hour, :startHours, o.exposedAt) GROUP BY o.id""")
    fun windowTotals(ids: List<String>, experimentKey: String, eventName: String,
                     startHours: Int, currency: String?): List<WindowTotals>

    // Aggregate refunds separately. Joining multiple refunds into the purchase sum would inflate gross sales.
    @Query("""SELECT o.id AS observationId, SUM(CAST(r.amountMinor AS bigdecimal)) AS refunded
        FROM AnalysisObservationEntity o JOIN ConversionLogEntity c ON c.userId = o.userId AND c.variant = o.variant
        JOIN RevenueRefundEntity r ON r.purchaseId = c.id
        WHERE o.id IN :ids AND c.eventName = :eventName AND c.timestamp >= o.exposedAt
          AND c.timestamp < o.outcomeEndsAt AND r.occurredAt < o.maturesAt AND """ + ELIGIBLE_CONVERSION +
        " GROUP BY o.id")
    fun windowRefunds(ids: List<String>, experimentKey: String, eventName: String): List<WindowRefunds>

    @Query("SELECT COUNT(c) FROM ConversionLogEntity c WHERE " + ELIGIBLE_CONVERSION +
        " AND c.userId = :userId AND c.variant = :variant AND c.eventName = :eventName AND c.timestamp >= :start AND c.timestamp < :end")
    fun countWindowConversions(experimentKey: String, userId: String, variant: String, eventName: String,
        start: java.time.LocalDateTime, end: java.time.LocalDateTime): Long

    @Query("SELECT c.variant, COUNT(DISTINCT c.userId) FROM ConversionLogEntity c WHERE " +
        ELIGIBLE_CONVERSION + " AND c.eventName = :eventName GROUP BY c.variant")
    fun countConversionsByVariant(experimentKey: String, eventName: String): List<Array<Any>>

    @Query("SELECT c.eventName, c.variant, COUNT(DISTINCT c.userId), COUNT(c) FROM ConversionLogEntity c WHERE " +
        ELIGIBLE_CONVERSION + " GROUP BY c.eventName, c.variant ORDER BY c.eventName, c.variant")
    fun countEventsByVariant(experimentKey: String): List<Array<Any>>
}

data class FunnelEventRow(val id: Long, val userId: String, val variant: String, val eventName: String,
                          val timestamp: LocalDateTime)

/** Preserve the database's exact identity ordering when classifying a complete history for a user page. */
data class JourneyPatternEventRow(val id: Long, val userId: String, val variant: String, val eventName: String,
    val timestamp: LocalDateTime, val afterCursor: Boolean)

data class EventObservationRow(val eventName: String, val events: Long, val experiments: Long, val lastOccurredAt: LocalDateTime)
data class EventMetricRow(val eventName: String, val variant: String, val users: Long, val events: Long, val lastOccurredAt: LocalDateTime)

interface GuardrailUsers {
    val eventName: String?
    val variant: String
    val users: Long
}
