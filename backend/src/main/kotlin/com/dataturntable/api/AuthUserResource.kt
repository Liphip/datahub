package com.dataturntable.api

import com.dataturntable.auth.User
import com.dataturntable.audit.AuditService
import com.dataturntable.security.AbilityEvaluator
import com.dataturntable.security.SecurityUtils
import com.dataturntable.service.GrafanaSyncService
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import jakarta.ws.rs.*
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import io.quarkus.elytron.security.common.BcryptUtil
import java.util.UUID

@Path("/api/internal/v1/auth-users")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
/**
 * Defines the class `AuthUserResource`, the contract implemented by this source unit.
 */
class AuthUserResource {
    companion object {
        const val MIN_PASSWORD_LENGTH = 8
    }

    @Inject
    lateinit var jwt: JsonWebToken

    @PersistenceContext
    lateinit var em: EntityManager

    @Inject
    lateinit var grafanaSyncService: GrafanaSyncService

    @Inject
    lateinit var audit: AuditService

    /**
     * Retrieves or enumerates the requested state.
     */
    private fun getTenantIdFromToken(): String? {
        val tid = jwt.getClaim("tenantId") as? String
        return if (tid.isNullOrBlank()) null else tid
    }

    /**
     * Implements `currentUser` for this source unit.
     */
    private fun currentUser(): User? {
        return try {
            jwt.subject?.let { em.find(User::class.java, UUID.fromString(it)) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Implements `resolveTenantIdOrBadRequest` for this source unit.
     */
    private fun resolveTenantIdOrBadRequest(tenantIdQuery: String?): String? {
        return tenantIdQuery ?: getTenantIdFromToken()
    }

    /**
     * Implements `userHasMembershipInTenant` for this source unit.
     */
    private fun userHasMembershipInTenant(user: User, tenantId: UUID): Boolean {
        // Service accounts belong to their API key and are managed there.
        return !user.isServiceAccount && user.memberships.any { membership -> membership.tenant?.id == tenantId }
    }

    /**
     * Whoever sets the password or address of an account can sign in as that person. So [actor]
     * needs `user:write` in every tenant of the account and every permission the account has there.
     */
    private fun administersAccount(actor: User, account: User): Boolean =
        actor.isSuperAdmin() || (!account.isSuperAdmin() && account.memberships.all { m ->
            m.tenant?.id?.let { tenant ->
                val held = m.role?.definedAbilities().orEmpty() + AbilityEvaluator.parse(m.abilities) + m.grantedAbilities.map { it.value } + account.getAllAbilities(tenant)
                actor.hasAbility("user:write", tenant) && SecurityUtils.notGrantable(actor, tenant, held).isEmpty()
            } == true
        })

    /** IAM-08: somebody must be left who can administer the installation. */
    private fun isLastPlatformAdministrator(user: User): Boolean = user.isSuperAdmin() && user.isActive &&
        em.createQuery("SELECT COUNT(u) FROM User u WHERE u.isSuperadmin = true AND u.isActive = true AND u.id <> :id", java.lang.Long::class.java)
            .setParameter("id", user.id).singleResult.toLong() == 0L

    /**
     * Implements `extractPassword` for this source unit.
     */
    private fun extractPassword(request: Map<String, Any>): String? {
        return (request["password"] as? String)?.takeIf { it.isNotBlank() }
    }

    /**
     * Evaluates the named capability or state predicate.
     */
    private fun hashForStorage(password: String): String {
        return BcryptUtil.bcryptHash(password)
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseUuid(value: String, field: String): UUID {
        return try {
            UUID.fromString(value)
        } catch (_: Exception) {
            throw WebApplicationException(Response.status(400).entity(mapOf("error" to "Invalid $field")).build())
        }
    }

    @GET
    /**
     * Retrieves or enumerates the requested state.
     */
    fun list(@QueryParam("tenantId") tenantId: String?): Response {
        val resolvedTenantId = resolveTenantIdOrBadRequest(tenantId)
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = try {
            parseUuid(resolvedTenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }

        val currentUser = currentUser()
        if (currentUser == null || !SecurityUtils.canAccessTenant(currentUser, resolvedTenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, resolvedTenantId, "user:read")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        val users = em.createQuery(
            "SELECT DISTINCT u FROM User u JOIN u.memberships m WHERE m.tenant.id = :tenantId AND u.isServiceAccount = false",
            User::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .resultList
        return Response.ok(
            users.map {
                mapOf(
                    "id" to it.id,
                    "email" to it.email,
                    "firstName" to it.firstName,
                    "lastName" to it.lastName,
                    "isActive" to it.isActive
                )
            }
        ).build()
    }

    @POST
    @Transactional
    /**
     * Creates or persists the requested state.
     */
    fun create(@QueryParam("tenantId") tenantIdQuery: String?, request: Map<String, Any>): Response {
        val currentUser = currentUser()
        val tenantId = resolveTenantIdOrBadRequest(tenantIdQuery)
        if (currentUser == null || tenantId == null || !SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "user:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        val email = request["email"] as? String
            ?: return Response.status(400).entity(mapOf("error" to "Email is required")).build()
        val password = extractPassword(request)
            ?: return Response.status(400).entity(mapOf("error" to "Password is required")).build()
        if (password.length < MIN_PASSWORD_LENGTH) {
            return Response.status(400).entity(mapOf("error" to "Password must have at least $MIN_PASSWORD_LENGTH characters")).build()
        }

        val existingUser = em.createQuery("SELECT u FROM User u WHERE u.email = :email", User::class.java)
            .setParameter("email", email)
            .resultList
            .firstOrNull()
        if (existingUser != null) {
            return Response.status(409).entity(mapOf("error" to "Auth user already exists")).build()
        }

        val user = User().apply {
            this.email = email
            this.passwordHash = hashForStorage(password)
            this.firstName = request["firstName"] as? String
            this.lastName = request["lastName"] as? String
            this.isActive = true
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        user.persist()
        grafanaSyncService.queueUserSync(user)
        audit.record(
            actorId = currentUser.id,
            tenantId = parseUuid(tenantId, "tenantId"),
            action = "identity.user.created",
            resourceType = "auth_user",
            resourceId = user.id.toString(),
            metadata = mapOf("outcome" to "succeeded")
        )

        return Response.status(201).entity(mapOf("id" to user.id, "email" to user.email)).build()
    }

    @GET
    @Path("/{id}")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun get(@PathParam("id") id: String, @QueryParam("tenantId") tenantIdQuery: String?): Response {
        val userId = try {
            parseUuid(id, "user id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val user = em.find(User::class.java, userId)
            ?: return Response.status(404).entity(mapOf("error" to "User not found")).build()

        val tenantId = resolveTenantIdOrBadRequest(tenantIdQuery)
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val currentUser = currentUser()
        if (currentUser == null || tenantId == null || !SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "user:read")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        if (!userHasMembershipInTenant(user, tenantUuid)) {
            return Response.status(404).entity(mapOf("error" to "User not found")).build()
        }

        return Response.ok(
            mapOf(
                "id" to user.id,
                "email" to user.email,
                "firstName" to user.firstName,
                "lastName" to user.lastName,
                "isActive" to user.isActive
            )
        ).build()
    }

    @PATCH
    @Path("/{id}")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun update(@PathParam("id") id: String, @QueryParam("tenantId") tenantIdQuery: String?, request: Map<String, Any>): Response {
        val userId = try {
            parseUuid(id, "user id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val user = em.find(User::class.java, userId)
            ?: return Response.status(404).entity(mapOf("error" to "User not found")).build()

        val tenantId = resolveTenantIdOrBadRequest(tenantIdQuery)
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val currentUser = currentUser()
        if (currentUser == null || tenantId == null || !SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "user:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        if (!userHasMembershipInTenant(user, tenantUuid)) {
            return Response.status(404).entity(mapOf("error" to "User not found")).build()
        }

        // These act on the whole account, not on the membership: whoever changes them must
        // administer every tenant the account belongs to, otherwise a tenant administrator could
        // take over an account with more rights elsewhere by setting its password.
        val accountFields = request.keys.any { it in setOf("email", "password", "isActive") }
        if (accountFields && currentUser.id != user.id && !administersAccount(currentUser, user)) {
            return Response.status(403).entity(mapOf("error" to "This account has permissions, or belongs to tenants, that you do not have yourself; ask a platform administrator")).build()
        }

        if (request["isActive"] == false && isLastPlatformAdministrator(user)) {
            return Response.status(409).entity(mapOf("error" to "The last active platform administrator cannot be deactivated")).build()
        }

        var authorizationChanged = false
        request["email"]?.let { user.email = it as String }
        extractPassword(request)?.let {
            if (it.length < MIN_PASSWORD_LENGTH) {
                return Response.status(400).entity(mapOf("error" to "Password must have at least $MIN_PASSWORD_LENGTH characters")).build()
            }
            user.passwordHash = hashForStorage(it)
            authorizationChanged = true
        }
        request["firstName"]?.let { user.firstName = it as String }
        request["lastName"]?.let { user.lastName = it as String }
        request["isActive"]?.let {
            user.isActive = it as Boolean
            authorizationChanged = true
        }
        if (authorizationChanged) user.authorizationVersion++
        user.updatedAt = java.time.Instant.now()
        user.persist()
        grafanaSyncService.queueUserSync(user)
        val action = when {
            extractPassword(request) != null -> "identity.user.password.changed"
            request["isActive"] == false -> "identity.user.deactivated"
            request["isActive"] == true -> "identity.user.activated"
            else -> "identity.user.updated"
        }
        audit.record(
            actorId = currentUser.id,
            tenantId = tenantUuid,
            action = action,
            resourceType = "auth_user",
            resourceId = user.id.toString(),
            metadata = mapOf("outcome" to "succeeded")
        )

        return Response.ok(mapOf("id" to user.id, "email" to user.email)).build()
    }

    @DELETE
    @Path("/{id}")
    @Transactional
    /**
     * Removes, stops, or releases the requested state.
     */
    fun delete(@PathParam("id") id: String, @QueryParam("tenantId") tenantIdQuery: String?): Response {
        val userId = try {
            parseUuid(id, "user id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val user = em.find(User::class.java, userId)
            ?: return Response.status(404).entity(mapOf("error" to "User not found")).build()

        val tenantId = resolveTenantIdOrBadRequest(tenantIdQuery)
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val currentUser = currentUser()
        if (currentUser == null || tenantId == null || !SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "user:delete")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        if (!userHasMembershipInTenant(user, tenantUuid)) {
            return Response.status(404).entity(mapOf("error" to "User not found")).build()
        }

        if (user.isSuperAdmin() && !currentUser.isSuperAdmin()) {
            return Response.status(403).entity(mapOf("error" to "Only a platform administrator can remove a platform administrator")).build()
        }

        val membershipToRemove = user.memberships.firstOrNull { it.tenant?.id == tenantUuid }
            ?: return Response.status(404).entity(mapOf("error" to "User not found")).build()
        val removedMembershipId = membershipToRemove.id
        val removedTenantId = membershipToRemove.tenant?.id
        val removedTenantName = membershipToRemove.tenant?.name
        val removedUserId = membershipToRemove.authUser?.id
        val removedUserEmail = membershipToRemove.authUser?.email
        // Out of the loaded list as well, whose cascade would otherwise keep it.
        user.memberships.remove(membershipToRemove)
        membershipToRemove.delete()
        if (removedMembershipId != null) {
            grafanaSyncService.queueMembershipDeletion(
                removedMembershipId,
                removedTenantId,
                removedUserId,
                removedTenantName,
                removedUserEmail
            )
        }

        val remainingMemberships = em.createQuery(
            "SELECT COUNT(m) FROM Membership m WHERE m.authUser.id = :userId",
            java.lang.Long::class.java
        )
            .setParameter("userId", userId)
            .singleResult

        // The account of a platform administrator does not depend on memberships.
        val deleteAccount = remainingMemberships == 0L && !user.isSuperAdmin()
        if (deleteAccount) {
            grafanaSyncService.queueUserDeletion(userId, user.email, user.firstName, user.lastName)
            user.delete()
        } else {
            grafanaSyncService.queueUserSync(user)
        }
        audit.record(
            actorId = currentUser.id,
            tenantId = tenantUuid,
            action = "identity.user.removed_from_tenant",
            resourceType = "auth_user",
            resourceId = userId.toString(),
            metadata = mapOf("outcome" to "succeeded", "userDeleted" to deleteAccount)
        )
        return Response.noContent().build()
    }
}
