package com.dataturntable.events

import com.dataturntable.engine.PendingRunReaper
import com.dataturntable.engine.PipelineRunQueue
import com.dataturntable.pipeline.Pipeline
import com.dataturntable.pipeline.PipelineRun
import com.dataturntable.pipeline.PipelineRunStatus
import com.dataturntable.security.EncryptionUtils
import com.dataturntable.security.SensitiveDataRedactor
import com.fasterxml.jackson.databind.node.ObjectNode
import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import java.time.Instant
import java.util.UUID

/** Records the executors could not process: kept for inspection, requeue or deletion (PIP-13). */
@ApplicationScoped
class ConsumerDeadLetterService {
    /** Why a dead letter cannot be requeued, in words for the administrator. */
    class NotRequeueableException(message: String) : RuntimeException(message)

    @PersistenceContext lateinit var em: EntityManager
    @Inject lateinit var redactor: SensitiveDataRedactor
    /** Looked up late: the queue is only needed to requeue. */
    @Inject lateinit var queue: Instance<PipelineRunQueue>
    private val mapper = com.dataturntable.json.JsonObjectMappers.create()

    /** [id]: a stable id makes recording the same record again a no-op. */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    fun record(channel: String, payload: String, reason: String, id: UUID = UUID.randomUUID()) {
        if (em.find(ConsumerDeadLetter::class.java, id) != null) return
        em.persist(ConsumerDeadLetter().apply {
            this.id = id
            this.channel = channel
            this.payload = redactor.text(payload) ?: ""
            this.rawPayload = EncryptionUtils.encrypt(payload)
            this.error = redactor.text(reason) ?: ""
        })
    }

    fun list(limit: Int): List<ConsumerDeadLetter> = em.createQuery(
        "SELECT d FROM ConsumerDeadLetter d ORDER BY d.createdAt DESC", ConsumerDeadLetter::class.java
    ).setMaxResults(limit.coerceIn(1, 500)).resultList

    @Transactional
    fun delete(id: UUID): Boolean =
        em.createQuery("DELETE FROM ConsumerDeadLetter d WHERE d.id = :id").setParameter("id", id).executeUpdate() > 0

    /**
     * Puts the original record back on the pipeline queue under its run id, so it still runs at
     * most once. [targetPipelineId] replaces a pipeline that no longer exists; it must belong to
     * the tenant the record was received for. Returns the pipeline, or null for an unknown [id].
     */
    fun requeue(id: UUID, targetPipelineId: UUID?, userId: UUID?): Pipeline? = QuarkusTransaction.requiringNew().call {
        // Locked until the record is on the queue: a second click waits and is then refused.
        val letter = em.find(ConsumerDeadLetter::class.java, id, LockModeType.PESSIMISTIC_WRITE) ?: return@call null
        if (letter.requeuedAt != null) throw NotRequeueableException("Already requeued")
        val raw = letter.rawPayload ?: throw NotRequeueableException("Recorded by an earlier version without its original content")
        val message = runCatching { mapper.readTree(EncryptionUtils.decrypt(raw)) as? ObjectNode }.getOrNull()
            ?: throw NotRequeueableException("The record is not readable JSON and would fail again")
        val runId = uuid(message.path("runId").asText()) ?: throw NotRequeueableException("The record has no valid run id and would fail again")

        val data = message.get("data") as? ObjectNode
        val pipelineId = targetPipelineId ?: uuid(message.path("pipelineId").asText())
        val pipeline = pipelineId?.let { em.find(Pipeline::class.java, it) }
            ?: throw NotRequeueableException("The pipeline no longer exists; choose another one")
        if (targetPipelineId != null && targetPipelineId.toString() != message.path("pipelineId").asText()) {
            val tenant = data?.path("_tenantId")?.asText()?.takeIf { it.isNotBlank() }
                ?: throw NotRequeueableException("The record does not say which tenant it belongs to, so it cannot go to another pipeline")
            if (tenant != pipeline.tenant?.id?.toString()) throw NotRequeueableException("The chosen pipeline belongs to another tenant")
            message.put("pipelineId", targetPipelineId.toString())
            data.put("_pipelineId", targetPipelineId.toString())
            data.remove("_pipelineVersionId")
        }
        // Not the version that was current when the record first arrived: the point of
        // requeueing is usually a corrected pipeline.
        message.put("queuedAt", Instant.now().toString())

        em.find(PipelineRun::class.java, runId, LockModeType.PESSIMISTIC_WRITE)?.let { run ->
            when {
                run.status == PipelineRunStatus.PENDING -> Unit
                run.status == PipelineRunStatus.FAILED && run.errorMessage == PendingRunReaper.REAPED_MESSAGE -> Unit
                // The executor gave this record up; without this its claim would block the new copy.
                run.status == PipelineRunStatus.RUNNING && letter.channel == GIVEN_UP_CHANNEL -> {
                    run.status = PipelineRunStatus.PENDING
                    run.recordPartition = null
                    run.recordOffset = null
                }
                else -> throw NotRequeueableException("Its run already ended as ${run.status}; retry it from the run history")
            }
        }
        letter.requeuedAt = Instant.now()
        letter.requeuedBy = userId
        em.flush()
        queue.get().republish(pipeline.id!!, mapper.writeValueAsString(message))
        pipeline.also { it.tenant?.id }
    }

    private fun uuid(value: String?): UUID? = runCatching { UUID.fromString(value) }.getOrNull()

    companion object {
        /** Records an executor gave up on after retrying infrastructure failures. */
        const val GIVEN_UP_CHANNEL = "pipeline-input.dlq"
    }
}
