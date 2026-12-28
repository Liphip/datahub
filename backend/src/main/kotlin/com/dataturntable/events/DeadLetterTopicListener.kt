package com.dataturntable.events

import io.smallrye.reactive.messaging.annotations.Blocking
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.util.UUID

/**
 * Copies `dataturntable.pipelines.input.dlq` into the dead letters shown in the UI. Records land
 * on that topic mostly because the database was unavailable, so they cannot be written there
 * directly; this listener waits until it is back.
 */
@ApplicationScoped
class DeadLetterTopicListener {
    private val log = Logger.getLogger(DeadLetterTopicListener::class.java)

    @Inject lateinit var deadLetters: ConsumerDeadLetterService

    @Incoming("pipeline-dead-letters")
    @Blocking
    fun onRecord(message: String, metadata: IncomingKafkaRecordMetadata<String, String>) {
        val reason = metadata.headers.lastHeader("dead-letter-reason")?.value()?.let { String(it) }
        store(message, reason, "${metadata.topic}|${metadata.partition}|${metadata.offset}")
    }

    internal fun store(message: String, reason: String?, position: String) {
        while (true) {
            try {
                deadLetters.record(ConsumerDeadLetterService.GIVEN_UP_CHANNEL, message, reason?.takeIf { it.isNotBlank() } ?: "Processing failed",
                    UUID.nameUUIDFromBytes(position.toByteArray()))
                return
            } catch (e: Exception) {
                log.warnf("Dead letter not stored yet (%s), trying again", e.message)
                Thread.sleep(RETRY_MS)
            }
        }
    }

    private companion object { const val RETRY_MS = 15_000L }
}
