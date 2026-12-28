package com.dataturntable.api

import com.dataturntable.auth.User
import com.dataturntable.grafana.GrafanaTargetInstance
import com.dataturntable.security.SecurityUtils
import com.dataturntable.service.GrafanaProvisioningService
import com.dataturntable.tenant.Tenant
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

/** One sign-in for the bundled components (IAM-09): the reverse proxy asks here before every request to them. */
@Path("/api/internal/v1/components")
@Produces(MediaType.APPLICATION_JSON)
@Authenticated
class ComponentAccessResource {
    @Inject lateinit var jwt: JsonWebToken
    @Inject lateinit var em: EntityManager
    @Inject lateinit var grafana: GrafanaProvisioningService

    private fun user(): User? = jwt.subject?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { em.find(User::class.java, it) }?.takeIf { !it.isServiceAccount }

    /** 204 with the name of the user for the component, 401 without a session, 403 without permission. */
    @GET
    @Path("/{component}/access")
    fun access(@PathParam("component") component: String): Response {
        val user = user() ?: return Response.status(401).build()
        val allowed = when (component) {
            "dashboard" -> user.isSuperAdmin() || user.memberships.isNotEmpty()
            "monitoring" -> user.isSuperAdmin()
            else -> false
        }
        return if (allowed) Response.noContent().header(USER, user.email).build() else Response.status(403).build()
    }

    /** Where the dashboards of a tenant are. */
    @GET
    @Path("/dashboard")
    fun dashboard(@QueryParam("tenantId") tenantId: String): Response {
        val user = user() ?: return Response.status(401).build()
        if (!SecurityUtils.canAccessTenant(user, tenantId) || !SecurityUtils.hasAbility(user, tenantId, "data:read")) return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        val name = em.find(Tenant::class.java, UUID.fromString(tenantId))?.name
        val organisation = name?.let { runCatching { grafana.organisation(GrafanaTargetInstance.DASHBOARD, it) }.getOrNull() }
        return Response.ok(mapOf("url" to organisation?.let { "/dashboard/?orgId=$it" })).build()
    }

    companion object { const val USER = "X-Component-User" }
}
