package com.dataturntable.events

import jakarta.persistence.*
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "consumer_dead_letters")
class ConsumerDeadLetter {
    @Id var id: UUID = UUID.randomUUID()
    @Column(nullable = false) var channel: String = ""
    /** Redacted, for display. */
    @Column(nullable = false, columnDefinition = "text") var payload: String = ""
    /** The record as it was received, encrypted; only used to requeue it, never returned. */
    @Column(name = "raw_payload", columnDefinition = "text") var rawPayload: String? = null
    @Column(nullable = false, columnDefinition = "text") var error: String = ""
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now()
    @Column(name = "requeued_at") var requeuedAt: Instant? = null
    @Column(name = "requeued_by") var requeuedBy: UUID? = null
}
