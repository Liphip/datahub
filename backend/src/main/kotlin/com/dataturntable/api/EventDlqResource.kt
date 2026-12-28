package com.dataturntable.api

import com.dataturntable.audit.AuditService
import com.dataturntable.auth.User
import com.dataturntable.engine.PipelineQueueUnavailableException
import com.dataturntable.events.ConsumerDeadLetterService
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

/**
 * Pipeline records the executors could not process: unparseable, addressed to a pipeline that no
 * longer exists, or given up after repeated infrastructure failures. Platform administrators
 * inspect them (redacted), requeue or delete them (PIP-13).
 */
@Path("/api/internal/v1/events/dlq")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
class EventDlqResource {
    @Inject lateinit var jwt: JsonWebToken
    @Inject lateinit var consumerDeadLetters: ConsumerDeadLetterService
    @Inject lateinit var audit: AuditService
    @PersistenceContext lateinit var em: EntityManager

    @GET
    fun list(@QueryParam("limit") limit: Int?): Response = listConsumer(limit)

    @GET
    @Path("/consumer")
    fun listConsumer(@QueryParam("limit") limit: Int?): Response {
        requirePlatformAdmin()?.let { return it }
        return Response.ok(consumerDeadLetters.list(limit ?: 100).map {
            mapOf("id" to it.id, "channel" to it.channel, "payload" to it.payload, "error" to it.error, "createdAt" to it.createdAt,
                "requeuedAt" to it.requeuedAt, "requeueable" to (it.requeuedAt == null && it.rawPayload != null))
        }).build()
    }

    data class RequeueRequest(var pipelineId: UUID? = null)

    /** Without a pipeline the record goes to the one it was received for. */
    @POST
    @Path("/{id}/requeue")
    @Consumes(MediaType.APPLICATION_JSON)
    fun requeue(@PathParam("id") id: UUID, request: RequeueRequest?): Response {
        val admin = currentPlatformAdmin() ?: return forbidden()
        val pipeline = try {
            consumerDeadLetters.requeue(id, request?.pipelineId, admin.id)
        } catch (e: ConsumerDeadLetterService.NotRequeueableException) {
            return Response.status(409).entity(mapOf("error" to e.message)).build()
        } catch (e: PipelineQueueUnavailableException) {
            return Response.status(503).entity(mapOf("error" to e.message)).build()
        } ?: return notFound()
        QuarkusTransaction.requiringNew().run {
            audit.record(admin.id, pipeline.tenant?.id, "dead_letter.requeued", "dead_letter", id.toString(),
                mapOf("pipelineId" to pipeline.id.toString(), "outcome" to "succeeded"))
        }
        return Response.ok(mapOf("pipelineId" to pipeline.id)).build()
    }

    @DELETE
    @Path("/{id}")
    fun delete(@PathParam("id") id: UUID): Response {
        val admin = currentPlatformAdmin() ?: return forbidden()
        if (!consumerDeadLetters.delete(id)) return notFound()
        QuarkusTransaction.requiringNew().run {
            audit.record(admin.id, null, "dead_letter.deleted", "dead_letter", id.toString(), mapOf("outcome" to "succeeded"))
        }
        return Response.noContent().build()
    }

    private fun notFound(): Response = Response.status(404).entity(mapOf("error" to "Dead letter not found")).build()

    private fun forbidden(): Response = Response.status(403).entity(mapOf("error" to "Platform administrator access required")).build()

    private fun requirePlatformAdmin(): Response? =
        if (currentPlatformAdmin() != null) null
        else forbidden()

    private fun currentPlatformAdmin(): User? = jwt.subject
        ?.let { runCatching { em.find(User::class.java, UUID.fromString(it)) }.getOrNull() }
        ?.takeIf(User::isSuperAdmin)
}
