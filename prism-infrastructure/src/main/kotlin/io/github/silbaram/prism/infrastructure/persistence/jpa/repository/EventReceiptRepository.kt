package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.EventReceiptEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface EventReceiptRepository : JpaRepository<EventReceiptEntity, String> {
    @Query("select r.payloadHash from EventReceiptEntity r where r.eventId = :eventId")
    fun findPayloadHashByEventId(eventId: String): String?
}
