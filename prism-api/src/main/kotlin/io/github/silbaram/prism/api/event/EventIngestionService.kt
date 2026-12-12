package io.github.silbaram.prism.api.event

import com.fasterxml.jackson.module.kotlin.readValue
import io.github.silbaram.prism.api.pipeline.PipelineMode
import io.github.silbaram.prism.common.rest.dto.event.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceException
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

@Service
class EventIngestionService(
    transactionManager: PlatformTransactionManager,
    private val entityManager: EntityManager,
    private val receipts: EventReceiptRepository,
    private val exposureWriter: DirectExposureWriter,
    private val impressions: ImpressionLogRepository,
    private val conversions: ConversionLogRepository,
    private val experiments: ExperimentRepository,
    private val outbox: PipelineOutboxRepository,
    private val pipeline: io.github.silbaram.prism.api.pipeline.PipelineProperties,
    private val populationExposures: PopulationExposureRepository,
    private val populationConversions: PopulationConversionRepository,
    private val policies: PopulationPolicyRepository,
    private val analysis: io.github.silbaram.prism.infrastructure.analysis.AnalysisRecorder
) {
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val mapper = EventPayload.mapper

    fun ingest(events: List<ClientEvent>): EventsResponse {
        // Same-batch events can precede their exposure on the wire.
        val (exposures, others) = events.partition { it.type == "exposure" && pipeline.mode == PipelineMode.DIRECT }
        val results = mutableMapOf<String, EventResult>()
        for (batch in exposures.chunked(DirectExposureWriter.MAX_BATCH_SIZE)) {
            val saved = if (batch.size == 1) null else try {
                batch.forEach(::validate)
                exposureWriter.write(batch)
            } catch (_: IllegalArgumentException) {
                null
            } catch (failure: RuntimeException) {
                if (!isStorageFailure(failure)) throw failure
                // The transaction has rolled back. Resolve racing IDs and failures independently.
                null
            }
            (saved ?: batch.map(::ingestOne)).associateByTo(results) { it.eventId }
        }
        others.sortedBy {
            when {
                it.type.endsWith("exposure") -> 0
                (it.extensions[Revenue.FIELD] as? Map<*, *>)?.containsKey("purchaseEventId") == true -> 2
                else -> 1
            }
        }.associateTo(results) { it.eventId to ingestOne(it) }
        return EventsResponse(events.map { results.getValue(it.eventId) })
    }

    private fun ingestOne(event: ClientEvent): EventResult {
        try { validate(event) } catch (e: IllegalArgumentException) {
            return EventResult(event.eventId, EventStatus.REJECTED, e.message)
        }
        return materialize(event, EventPayload.sha256(EventPayload.encode(event)))
    }

    /** receive() validated and keyed these immutable bytes before committing the inbox row. */
    internal fun ingestFromInbox(payload: String, payloadHash: String): EventResult =
        materialize(mapper.readValue<ClientEvent>(payload), payloadHash, payload)

    private fun materialize(event: ClientEvent, payloadHash: String, inboxPayload: String? = null): EventResult {
        return try {
            requireNotNull(transaction.execute {
                existingResult(event.eventId, payloadHash)?.let { return@execute it }
                // persist (not merge) reserves the global ID. A racing insert rolls this transaction back.
                entityManager.persist(EventReceiptEntity(event.eventId, payloadHash, event.configVersion))
                entityManager.flush()
                val time = LocalDateTime.ofInstant(Instant.parse(event.timestamp), ZoneOffset.UTC)
                if (event.type.startsWith("population_")) {
                    recordPopulation(event, time)
                } else if (event.type == "exposure") {
                    val experiment = requireNotNull(experiments.findByKey(event.experimentKey)) { "Unknown experiment" }
                    // Buffered events may use a previous config: never reassign against today's weights/status.
                    val recorded = impressions.saveAndFlush(ImpressionLogEntity(experimentKey = event.experimentKey,
                        variant = event.variant, userId = event.userId, timestamp = time, eventId = event.eventId))
                    analysis.exposure(recorded, event.analysis?.segments.orEmpty(), event.analysis?.baselineValue,
                        event.analysis?.baselineMeasuredAt?.let { LocalDateTime.ofInstant(Instant.parse(it), ZoneOffset.UTC) }, experiment)
                } else {
                    val exposureId = requireNotNull(event.exposureEventId)
                    val exposure = impressions.findByEventId(exposureId) ?: run {
                        require(!receipts.existsById(exposureId)) { "Referenced event is not an available exposure" }
                        throw MissingExposure()
                    }
                    require(exposure.userId == event.userId && exposure.experimentKey == event.experimentKey &&
                        exposure.variant == event.variant) { "Exposure identity or variant mismatch" }
                    require(receipts.findById(requireNotNull(event.exposureEventId)).orElse(null)?.configVersion == event.configVersion) {
                        "Exposure configuration mismatch"
                    }
                    val money = Revenue.parse(event)
                    if (money != null) require(time >= exposure.timestamp) { "Revenue precedes the referenced exposure" }
                    if (money?.purchaseEventId != null) {
                        refund(event, money, exposure, time)
                    } else if (event.type == PAGE_VIEW_EVENT) {
                        val page = PageViewContext.fromMetadata(event.extensions[PAGE_VIEW_CONTEXT])
                        entityManager.persist(PageViewEntity(impressionId = requireNotNull(exposure.id), experimentKey = event.experimentKey,
                            variant = event.variant, userId = event.userId, sessionId = page.sessionId, occurredAt = time,
                            path = page.path, entryPath = page.entryPath, referrerHost = page.referrerHost?.lowercase(java.util.Locale.ROOT),
                            utmSource = page.utmSource, utmMedium = page.utmMedium, utmCampaign = page.utmCampaign))
                    } else {
                        val recorded = conversions.saveAndFlush(ConversionLogEntity(experimentKey = event.experimentKey,
                            variant = event.variant, userId = event.userId, eventName = requireNotNull(event.eventName),
                            impressionId = exposure.id!!, timestamp = time, eventId = event.eventId,
                            amountMinor = money?.amountMinor, currency = money?.currency))
                        analysis.conversion(recorded)
                    }
                }
                if (pipeline.mode == PipelineMode.KAFKA) entityManager.persist(PipelineOutboxEntity(
                    event.eventId, "WAREHOUSE", inboxPayload ?: EventPayload.encode(event).decodeToString()))
                EventResult(event.eventId, EventStatus.ACCEPTED)
            })
        } catch (_: MissingExposure) {
            EventResult(event.eventId, EventStatus.RETRY, "Referenced exposure or purchase has not arrived")
        } catch (e: IllegalArgumentException) {
            EventResult(event.eventId, EventStatus.REJECTED, e.message)
        } catch (e: RuntimeException) {
            if (!isStorageFailure(e)) throw e
            // A competing insert may have won. Read its committed receipt after rollback.
            val result = try {
                transaction.execute { existingResult(event.eventId, payloadHash) }
            } catch (readError: RuntimeException) {
                if (!isStorageFailure(readError)) throw readError
                null
            }
            result ?: EventResult(event.eventId, EventStatus.RETRY, "Storage temporarily unavailable")
        }
    }

    private fun refund(event: ClientEvent, money: Revenue, exposure: ImpressionLogEntity, time: LocalDateTime) {
        val original = requireNotNull(money.purchaseEventId)
        val purchase = conversions.lockPurchase(original) ?: run {
            require(!receipts.existsById(original)) { "Referenced event is not a purchase" }
            throw MissingExposure()
        }
        val total = requireNotNull(purchase.amountMinor) { "Original conversion has no monetary value" }
        require(purchase.impressionId == exposure.id && purchase.eventName == event.eventName &&
            purchase.currency == money.currency && time >= purchase.timestamp) { "Refund does not match the original order" }
        require(money.amountMinor <= total - purchase.refundedMinor) { "Refund exceeds remaining order value" }
        purchase.refundedMinor += money.amountMinor
        val refund = RevenueRefundEntity(event.eventId, requireNotNull(purchase.id), money.amountMinor, time)
        entityManager.persist(refund)
        // Serialize reversals with finalization. Compare using the database timestamp precision.
        entityManager.flush()
        entityManager.refresh(refund)
        analysis.conversion(purchase, refund.occurredAt)
    }

    private fun isStorageFailure(error: RuntimeException) =
        error is DataAccessException || error is PersistenceException || error is TransactionException

    private fun existingResult(eventId: String, payloadHash: String): EventResult? {
        val previous = receipts.findPayloadHashByEventId(eventId) ?: return null
        return EventPayload.replay(eventId, previous, payloadHash)
    }

    fun validate(event: ClientEvent) {
        if (event.extensions.isNotEmpty()) {
            Revenue.parse(event)
            val reserved = setOf("eventId", "type", "userId", "experimentKey", "variant", "timestamp", "configVersion", "eventName", "exposureEventId", "analysis")
            require(event.extensions.size <= 16 && event.extensions.keys.all { it.isNotBlank() && it.length <= 64 && it !in reserved } &&
                mapper.writeValueAsBytes(event.extensions).size <= 16384) { "Invalid or oversized event extension metadata" }
        }
        fun uuid(value: String) = UUID.fromString(value).toString() == value
        require(uuid(event.eventId)) { "eventId must be a canonical UUID" }
        require(event.type in setOf("exposure", "conversion", "population_exposure", "population_conversion", PAGE_VIEW_EVENT)) {
            "Unknown event type"
        }
        require(listOf(event.userId, event.experimentKey, event.variant).all { it.isNotBlank() && it.length <= 255 }) {
            "Identity fields must contain 1-255 characters"
        }
        require(event.configVersion.matches(Regex("[0-9a-f]{64}"))) { "Invalid configVersion" }
        val time = try { Instant.parse(event.timestamp) } catch (_: Exception) {
            throw IllegalArgumentException("Invalid UTC timestamp")
        }
        require(isValidEventTime(time)) {
            "Timestamp outside MySQL TIMESTAMP range"
        }
        event.analysis?.let { require(event.type == "exposure") { "Analysis context is only allowed on experiment exposures" }; it.validate() }
        if (event.type == PAGE_VIEW_EVENT) {
            val exposureId = event.exposureEventId
            require(event.eventName == null && exposureId != null && uuid(exposureId) && exposureId != event.eventId) {
                "Page view must reference a different exposureEventId and omit eventName"
            }
            PageViewContext.fromMetadata(event.extensions[PAGE_VIEW_CONTEXT])
        } else if (event.type.endsWith("conversion")) {
            val name = event.eventName
            val exposureId = event.exposureEventId
            require(!name.isNullOrBlank() && name.length <= 255) { "Invalid eventName" }
            require(exposureId != null && uuid(exposureId) && exposureId != event.eventId) {
                "Conversion must reference a different exposureEventId"
            }
        } else require(event.eventName == null && event.exposureEventId == null) { "Invalid exposure fields" }
    }

    private class MissingExposure : RuntimeException()

    private fun recordPopulation(event: ClientEvent, time: LocalDateTime) {
        val policy = policies.findById(1).orElseThrow()
        require(policy.holdoutBasisPoints != null && policy.holdoutKey == event.experimentKey) { "Unknown population cohort" }
        val cohort = if (policy.toDomain().excludes(event.userId)) "HOLDOUT" else "ELIGIBLE"
        require(event.variant == cohort) { "Population cohort mismatch" }
        if (event.type == "population_exposure") {
            entityManager.persist(PopulationExposureEntity(event.eventId, policy.holdoutKey, event.userId, cohort, time))
        } else {
            val exposureId = requireNotNull(event.exposureEventId)
            val exposure = populationExposures.findById(exposureId).orElse(null) ?: run {
                require(!receipts.existsById(exposureId)) { "Referenced event is not a population exposure" }
                throw MissingExposure()
            }
            require(exposure.cohortKey == policy.holdoutKey && exposure.userId == event.userId && exposure.variant == cohort &&
                receipts.findById(exposureId).orElseThrow().configVersion == event.configVersion) { "Population exposure mismatch" }
            entityManager.persist(PopulationConversionEntity(event.eventId, policy.holdoutKey, event.userId, cohort,
                requireNotNull(event.eventName), exposureId, time))
        }
    }
}
