package com.dataturntable.api

import com.dataturntable.audit.AuditService
import com.dataturntable.auth.User
import com.dataturntable.connectors.mqtt.BrokerUserProvisioner
import com.dataturntable.system.BackupService
import com.dataturntable.system.ComponentInventory
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
import jakarta.ws.rs.*
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

/** Operation of the installation (UI-18): system administrators only. */
@Path("/api/internal/v1/system")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
class SystemResource {
    @Inject lateinit var jwt: JsonWebToken
    @Inject lateinit var em: EntityManager
    @Inject lateinit var audit: AuditService
    @Inject lateinit var inventory: ComponentInventory
    @Inject lateinit var backups: BackupService
    @Inject lateinit var brokerUsers: BrokerUserProvisioner

    @ConfigProperty(name = "quarkus.application.version", defaultValue = "unknown")
    lateinit var version: String

    @ConfigProperty(name = "dataturntable.grafana.monitoring.enabled", defaultValue = "false")
    var monitoring: Boolean = false

    private fun error(status: Int, message: String?) = Response.status(status).entity(mapOf("error" to message)).build()

    private fun asSystemAdministrator(block: (User) -> Response): Response {
        val user = jwt.subject?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { em.find(User::class.java, it) } ?: return error(401, "Unauthorized")
        if (!user.isSuperAdmin()) return error(403, "Platform administrator access required")
        return try { block(user) } catch (e: IllegalArgumentException) { error(400, e.message) } catch (e: BackupService.BackupRefusedException) { error(409, e.message) } catch (e: NoSuchElementException) { error(404, e.message) }
    }

    @GET
    @Path("/status")
    fun status(): Response = asSystemAdministrator {
        val found = inventory.read()
        Response.ok(mapOf("version" to version, "platform" to found.platform, "components" to found.components, "error" to found.error,
            "monitoringUrl" to if (monitoring) "/monitoring/" else null, "brokerUsers" to brokerUsers.state())).build()
    }

    @GET
    @Path("/backups")
    fun backups(): Response = asSystemAdministrator {
        // A destination that cannot be reached must not hide the schedule and the last error.
        val (items, problem) = try { backups.list() to null } catch (e: Exception) { emptyList<Map<String, Any?>>() to (e.message ?: e.javaClass.simpleName) }
        Response.ok(mapOf("destination" to backups.storage?.description, "schedule" to backups.schedule(), "activity" to backups.activity(), "items" to items, "error" to problem)).build()
    }

    @POST
    @Path("/backups")
    @Consumes(MediaType.WILDCARD)
    fun startBackup(): Response = asSystemAdministrator { user -> Response.accepted(mapOf("id" to backups.startBackup(user.id))).build() }

    @PUT
    @Path("/backups/schedule")
    @Transactional
    fun schedule(body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        val current = backups.schedule()
        val next = BackupService.Schedule(body["enabled"] as? Boolean ?: current.enabled, body["time"]?.toString() ?: current.time, body["zone"]?.toString() ?: current.zone, (body["keep"] as? Number)?.toInt() ?: current.keep)
        backups.saveSchedule(next)
        audit.record(user.id, null, "system.backup.schedule.updated", "backup", null, mapOf("outcome" to "succeeded", "enabled" to next.enabled, "time" to next.time, "zone" to next.zone, "keep" to next.keep))
        Response.ok(next).build()
    }

    @DELETE
    @Path("/backups/{id}")
    @Transactional
    fun deleteBackup(@PathParam("id") id: String): Response = asSystemAdministrator { user ->
        backups.delete(id)
        audit.record(user.id, null, "system.backup.deleted", "backup", id, mapOf("outcome" to "succeeded"))
        Response.noContent().build()
    }

    /** Replaces the current data. `{"confirm": "<id>"}` repeats the backup's id. */
    @POST
    @Path("/backups/{id}/restore")
    fun restore(@PathParam("id") id: String, body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        if (body["confirm"] != id) throw IllegalArgumentException("confirm must repeat the id of the backup")
        backups.startRestore(id, user.id)
        Response.accepted(mapOf("id" to id)).build()
    }
}
