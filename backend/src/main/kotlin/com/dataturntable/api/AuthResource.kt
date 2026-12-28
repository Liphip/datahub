package com.dataturntable.api

import com.dataturntable.audit.AuditService
import com.dataturntable.dto.*
import com.dataturntable.security.BrowserSession
import com.dataturntable.security.LoginThrottle
import com.dataturntable.service.AuthService
import com.dataturntable.service.SetupCodeException
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.validation.Valid
import jakarta.ws.rs.*
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo
import org.eclipse.microprofile.jwt.JsonWebToken

@Path("/api/internal/v1/auth")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
/**
 * Defines the class `AuthResource`, the contract implemented by this source unit.
 */
class AuthResource {
    
    @Inject
    lateinit var authService: AuthService
    
    @Inject
    lateinit var jwt: JsonWebToken

    @Inject
    lateinit var audit: AuditService

    @Inject
    lateinit var throttle: LoginThrottle
    
    @POST
    @Path("/login")
    /**
     * Implements `login` for this source unit.
     */
    fun login(
        @Valid request: LoginRequest,
        @HeaderParam(BrowserSession.CLIENT_HEADER) client: String?, @HeaderParam("X-Forwarded-Proto") proto: String?, @Context uri: UriInfo,
    ): Response {
        throttle.retryAfter(request.email)?.let { seconds ->
            return Response.status(429).header("Retry-After", seconds)
                .entity(mapOf("error" to "Too many failed logins. Try again later.")).build()
        }
        return try {
            val response = authService.login(request) ?: throw SecurityException("Invalid credentials")
            throttle.succeeded(request.email)
            audit.record(
                actorId = java.util.UUID.fromString(response.user.id),
                tenantId = response.user.tenantId?.let(::uuidOrNull),
                action = "auth.login.succeeded",
                resourceType = "auth_user",
                resourceId = response.user.id,
                metadata = mapOf("outcome" to "succeeded")
            )
            BrowserSession.respond(200, response, client, uri, proto).build()
        } catch (e: SecurityException) {
            throttle.failed(request.email)
            audit.record(
                actorId = null,
                tenantId = null,
                action = "auth.login.failed",
                resourceType = "auth_user",
                resourceId = null,
                metadata = mapOf("outcome" to "failed")
            )
            Response.status(401).entity(mapOf("error" to "Invalid credentials")).build()
        }
    }
    
    /**
     * Ends the browser session. The cookie is all there is to end; to invalidate tokens that were
     * already issued, an administrator changes or deactivates the account.
     */
    @POST
    @Path("/logout")
    @Consumes(MediaType.WILDCARD)
    fun logout(@HeaderParam("X-Forwarded-Proto") proto: String?, @Context uri: UriInfo): Response =
        Response.noContent().header("Set-Cookie", BrowserSession.cookie("", uri, proto, 0)).build()

    @POST
    @Path("/register")
    /**
     * Creates or persists the requested state.
     */
    fun register(
        @Valid request: SetupRequest,
        @HeaderParam(BrowserSession.CLIENT_HEADER) client: String?, @HeaderParam("X-Forwarded-Proto") proto: String?, @Context uri: UriInfo,
    ): Response {
        return try {
            val setupResponse = authService.setup(request)
            val auth = authService.login(LoginRequest(request.email, setupResponse.password, setupResponse.user.tenantId))
                ?: return Response.status(401).entity(mapOf("error" to "Unable to authenticate registered user")).build()

            audit.record(
                actorId = java.util.UUID.fromString(auth.user.id),
                tenantId = auth.user.tenantId?.let(::uuidOrNull),
                action = "auth.registration.completed",
                resourceType = "auth_user",
                resourceId = auth.user.id,
                metadata = mapOf("outcome" to "succeeded")
            )
            BrowserSession.respond(201, auth, client, uri, proto).build()
        } catch (e: SetupCodeException) {
            Response.status(403).entity(mapOf("error" to e.message)).build()
        } catch (e: IllegalStateException) {
            Response.status(409).entity(mapOf("error" to (e.message ?: "Setup already completed"))).build()
        } catch (e: IllegalArgumentException) {
            Response.status(400).entity(mapOf("error" to (e.message ?: "Bad request"))).build()
        } catch (e: SecurityException) {
            Response.status(401).entity(mapOf("error" to "Registration failed")).build()
        }
    }

    @POST
    @Path("/setup")
    /**
     * Updates the requested state.
     */
    fun setup(@Valid request: SetupRequest): Response {
        return try {
            val response = authService.setup(request)
            audit.record(
                actorId = java.util.UUID.fromString(response.user.id),
                tenantId = response.user.tenantId?.let(::uuidOrNull),
                action = "auth.setup.completed",
                resourceType = "auth_user",
                resourceId = response.user.id,
                metadata = mapOf("outcome" to "succeeded")
            )
            Response.status(201).entity(response).build()
        } catch (e: SetupCodeException) {
            Response.status(403).entity(mapOf("error" to e.message)).build()
        } catch (e: IllegalStateException) {
            Response.status(409).entity(mapOf("error" to (e.message ?: "Setup already completed"))).build()
        } catch (e: IllegalArgumentException) {
            Response.status(400).entity(mapOf("error" to (e.message ?: "Bad request"))).build()
        }
    }
    
    @GET
    @Path("/me")
    @Authenticated
    /**
     * Implements `me` for this source unit.
     */
    fun me(): Response {
        val user = authService.getUserFromJwt()
        return if (user != null) {
            Response.ok(user).build()
        } else {
            Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        }
    }

    /** `{"currentPassword", "newPassword"}`. Ends all other sessions of the user. */
    @POST
    @Path("/password")
    @Authenticated
    fun changePassword(
        request: Map<String, String>,
        @HeaderParam(BrowserSession.CLIENT_HEADER) client: String?, @HeaderParam("X-Forwarded-Proto") proto: String?, @Context uri: UriInfo,
    ): Response {
        val userId = jwt.subject?.let(::uuidOrNull) ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val new = request["newPassword"].orEmpty()
        if (new.isBlank() || new.length < AuthUserResource.MIN_PASSWORD_LENGTH) {
            return Response.status(400).entity(mapOf("error" to "Password must have at least ${AuthUserResource.MIN_PASSWORD_LENGTH} characters")).build()
        }
        // A stolen session must not be able to try passwords without limit.
        val attempts = "password-change:$userId"
        throttle.retryAfter(attempts)?.let { seconds ->
            return Response.status(429).header("Retry-After", seconds).entity(mapOf("error" to "Too many failed attempts. Try again later.")).build()
        }
        return try {
            val response = authService.changePassword(jwt, request["currentPassword"].orEmpty(), new)
            throttle.succeeded(attempts)
            audit.record(userId, response.user.tenantId?.let(::uuidOrNull), "auth.password.changed", "auth_user", userId.toString(), mapOf("outcome" to "succeeded"))
            BrowserSession.respond(200, response, client, uri, proto).build()
        } catch (e: SecurityException) {
            throttle.failed(attempts)
            audit.record(userId, null, "auth.password.change_refused", "auth_user", userId.toString(), mapOf("outcome" to "failed"))
            Response.status(403).entity(mapOf("error" to e.message)).build()
        }
    }

    @GET
    @Path("/tenants")
    @Authenticated
    /**
     * Retrieves or enumerates the requested state.
     */
    fun listTenantContexts(): Response {
        val subject = jwt.subject ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val userId = try {
            java.util.UUID.fromString(subject)
        } catch (_: Exception) {
            return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        }

        val contexts = authService.getTenantContexts(userId)
        return Response.ok(contexts).build()
    }

    @POST
    @Path("/switch-tenant")
    @Authenticated
    /**
     * Implements `switchTenant` for this source unit.
     */
    fun switchTenant(
        request: Map<String, String>,
        @HeaderParam(BrowserSession.CLIENT_HEADER) client: String?, @HeaderParam("X-Forwarded-Proto") proto: String?, @Context uri: UriInfo,
    ): Response {
        val subject = jwt.subject ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val userId = try {
            java.util.UUID.fromString(subject)
        } catch (_: Exception) {
            return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        }
        val tenantId = request["tenantId"]
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()

        return try {
            val response = authService.switchTenant(userId, tenantId, AuthService.sessionStart(jwt))
            audit.record(
                actorId = userId,
                tenantId = response.user.tenantId?.let(::uuidOrNull),
                action = "auth.tenant.switched",
                resourceType = "tenant",
                resourceId = response.user.tenantId,
                metadata = mapOf("outcome" to "succeeded")
            )
            BrowserSession.respond(200, response, client, uri, proto).build()
        } catch (e: IllegalArgumentException) {
            Response.status(400).entity(mapOf("error" to (e.message ?: "Bad request"))).build()
        } catch (e: NotFoundException) {
            Response.status(404).entity(mapOf("error" to "Tenant not found")).build()
        } catch (e: SecurityException) {
            Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
    }

    private fun uuidOrNull(value: String): java.util.UUID? = try {
        java.util.UUID.fromString(value)
    } catch (_: IllegalArgumentException) {
        null
    }
}
