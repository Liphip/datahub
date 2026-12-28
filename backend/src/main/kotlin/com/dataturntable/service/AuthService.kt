package com.dataturntable.service

import com.dataturntable.auth.User
import com.dataturntable.dto.*
import com.dataturntable.security.BrowserSession
import com.dataturntable.tenant.Membership
import com.dataturntable.tenant.Tenant
import io.smallrye.jwt.build.Jwt
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import jakarta.ws.rs.NotFoundException
import org.eclipse.microprofile.jwt.JsonWebToken
import io.quarkus.elytron.security.common.BcryptUtil
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HashSet
import java.util.Optional
import java.util.UUID

class SetupCodeException : RuntimeException("The setup code is missing or wrong")

@ApplicationScoped
/**
 * Defines the class `AuthService`, the contract implemented by this source unit.
 */
class AuthService {
    
    @Inject
    lateinit var tenantService: TenantService
    
    @Inject
    lateinit var jwt: JsonWebToken
    
    @PersistenceContext
    lateinit var em: EntityManager
    
    @Inject
    lateinit var localLoginPolicy: com.dataturntable.auth.LocalLoginPolicy

    @Inject
    lateinit var grafanaSync: GrafanaSyncService

    @ConfigProperty(name = "dataturntable.auth.setup-code")
    lateinit var setupCode: Optional<String>

    private val secureRandom = SecureRandom()
    
    @Transactional
    /**
     * Implements `login` for this source unit.
     */
    fun login(request: LoginRequest): AuthResponse? {
        val user = findUserByEmail(request.email, request.tenantId)
        
        if (user == null || !user.isActive || user.isServiceAccount) {
            throw SecurityException("Invalid credentials")
        }
        
        if (!BcryptUtil.matches(request.password, user.passwordHash)) {
            throw SecurityException("Invalid credentials")
        }
        
        if (!localLoginPolicy.allows(user.id!!)) {
            throw SecurityException("Invalid credentials")
        }
        user.lastLoginAt = java.time.Instant.now()
        user.persist()
        
        val requestedTenantId = parseUuid(request.tenantId)
        if (requestedTenantId != null && !user.canAccessTenant(requestedTenantId)) {
            throw SecurityException("Invalid tenant context")
        }

        val token = generateJwtToken(user, requestedTenantId)
        return AuthResponse(token, toUserDto(user, requestedTenantId))
    }

    /** A new token for the session [current] belongs to; the caller has verified [current]. */
    @Transactional
    fun renew(current: JsonWebToken): String {
        val user = em.find(User::class.java, UUID.fromString(current.subject)) ?: throw SecurityException("Unauthorized")
        return generateJwtToken(user, parseUuid(current.getClaim<Any>("tenantId")?.toString()), sessionStart(current))
    }

    companion object {
        /** When the user logged in, as opposed to when this token was issued. */
        private const val SESSION_START = "sessionStart"

        fun sessionStart(token: JsonWebToken): Long =
            token.getClaim<Any>(SESSION_START)?.toString()?.toLongOrNull() ?: token.issuedAtTime
    }

    /** Issue the existing local authorization token after an OIDC subject has been verified and linked. */
    @Transactional
    fun loginExternal(userId: UUID): AuthResponse {
        val user = em.find(User::class.java, userId) ?: throw SecurityException("Unauthorized")
        if (!user.isActive) throw SecurityException("Account is disabled")
        user.lastLoginAt = java.time.Instant.now()
        return AuthResponse(generateJwtToken(user), toUserDto(user))
    }

    /** Changes the user's own password and ends all their sessions; the answer starts a new one. */
    @Transactional
    fun changePassword(current: JsonWebToken, oldPassword: String, newPassword: String): AuthResponse {
        val user = em.find(User::class.java, UUID.fromString(current.subject)) ?: throw SecurityException("Unauthorized")
        if (user.isServiceAccount || !localLoginPolicy.allows(user.id!!) || !BcryptUtil.matches(oldPassword, user.passwordHash)) {
            throw SecurityException("The current password is wrong")
        }
        user.passwordHash = BcryptUtil.bcryptHash(newPassword)
        user.authorizationVersion++
        user.updatedAt = java.time.Instant.now()
        val tenant = parseUuid(current.getClaim<Any>("tenantId")?.toString())
        return AuthResponse(generateJwtToken(user, tenant), toUserDto(user, tenant))
    }

    @Transactional
    /**
     * Implements `switchTenant` for this source unit.
     */
    fun switchTenant(userId: UUID, tenantId: String, sessionStart: Long): AuthResponse {
        val tenantUuid = parseUuid(tenantId) ?: throw IllegalArgumentException("Invalid tenantId")
        val user = em.find(User::class.java, userId) ?: throw SecurityException("Unauthorized")
        // A management key authenticates each request; it must not turn into a session.
        if (user.isServiceAccount) throw SecurityException("Forbidden")
        if (em.find(Tenant::class.java, tenantUuid) == null) {
            throw NotFoundException("Tenant not found")
        }
        if (!user.isSuperAdmin() && user.getMembershipForTenant(tenantUuid) == null) {
            throw SecurityException("Forbidden")
        }

        val token = generateJwtToken(user, tenantUuid, sessionStart)
        return AuthResponse(token, toUserDto(user, tenantUuid))
    }

    @Transactional
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getTenantContexts(userId: UUID): List<TenantContextDto> {
        val memberships = em.createQuery(
            "SELECT m FROM Membership m JOIN FETCH m.tenant t LEFT JOIN FETCH m.role r WHERE m.authUser.id = :userId",
            Membership::class.java
        )
            .setParameter("userId", userId)
            .resultList

        return memberships.filter { it.isEffective() }.mapNotNull { membership ->
            val tenant = membership.tenant ?: return@mapNotNull null
            val tenantId = tenant.id ?: return@mapNotNull null
            TenantContextDto(
                tenantId = tenantId.toString(),
                tenantName = tenant.name ?: "Unnamed Tenant",
                roleName = membership.role?.name
            )
        }
    }
    
    /**
     * Retrieves or enumerates the requested state.
     */
    private fun findUserByEmail(email: String, tenantId: String?): User? {
        val query = if (tenantId != null) {
            // Find a user with the given email that has a membership in the requested tenant
            em.createQuery(
                "SELECT u FROM User u JOIN u.memberships m WHERE u.email = :email AND m.tenant.id = :tenantId",
                User::class.java
            )
                .setParameter("email", email)
                .setParameter("tenantId", UUID.fromString(tenantId))
        } else {
            em.createQuery("SELECT u FROM User u WHERE u.email = :email", User::class.java)
                .setParameter("email", email)
        }
        return query.resultList.firstOrNull()
    }
    
    @Transactional
    /**
     * Updates the requested state.
     */
    fun setup(request: SetupRequest): SetupResponse {
        val userCount = em.createQuery("SELECT count(u) FROM User u").singleResult as Long
        if (userCount > 0) {
            throw IllegalStateException("Setup already completed. Users exist in the system.")
        }
        // Until then whoever opens the installation first would become its administrator.
        val code = setupCode.orElse("").trim()
        if (code.isNotEmpty() && !MessageDigest.isEqual(code.toByteArray(), request.setupCode.orEmpty().trim().toByteArray())) {
            throw SetupCodeException()
        }
        
        val tenant = Tenant().apply {
            name = request.tenantName
            settings = "{}"
            quota = "{}"
            createdAt = java.time.Instant.now()
            updatedAt = java.time.Instant.now()
        }
        em.persist(tenant)
        
        // Create default roles for the root tenant
        tenantService.createDefaultRoles(tenant)
        em.flush()
        
        val generatedPassword = generateRandomPassword(16)
        val responsePassword = request.password?.takeIf { it.isNotBlank() } ?: generatedPassword
        
        val user = User().apply {
            this.email = request.email
            this.passwordHash = BcryptUtil.bcryptHash(responsePassword)
            this.firstName = "Admin"
            this.lastName = "User"
            this.isActive = true
            this.isSuperadmin = true
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        
        user.persist()
        em.flush()
        
        // Assign Tenant Admin membership for the root tenant
        val adminRole = em.createQuery(
            "SELECT r FROM Role r WHERE r.tenant.id = :tenantId AND r.name = :roleName",
            com.dataturntable.tenant.Role::class.java
        )
            .setParameter("tenantId", tenant.id)
            .setParameter("roleName", "Tenant Admin")
            .resultList
            .firstOrNull()
        val membership = com.dataturntable.tenant.Membership().apply {
            this.authUser = user
            this.tenant = tenant
            this.role = adminRole
            this.abilities = "[]"
            this.createdAt = java.time.Instant.now()
        }
        membership.persist()
        user.memberships.add(membership)
        grafanaSync.queueTenantSync(tenant)
        grafanaSync.queueMembershipSync(membership)
        grafanaSync.queueUserSync(user)

        return SetupResponse(
            email = user.email ?: request.email,
            password = responsePassword,
            user = toUserDto(user)
        )
    }

    
    /**
     * Implements `generateJwtToken` for this source unit.
     */
    private fun generateJwtToken(user: User, tenantContextId: UUID? = null, sessionStart: Long = java.time.Instant.now().epochSecond): String {
        val groups = HashSet<String>()
        if (user.isSuperAdmin()) groups.add("superadmin")

        // Prefer a root-tenant membership if present (superadmin scope), otherwise pick the first membership
        val primaryMembership = user.activeMemberships().firstOrNull { it.tenant?.parent == null }
            ?: user.activeMemberships().firstOrNull()

        val contextMembership = tenantContextId?.let { user.getMembershipForTenant(it) }

        (contextMembership?.role?.name ?: primaryMembership?.role?.name)?.let { groups.add(it) }

        val tenantId = tenantContextId?.toString() ?: primaryMembership?.tenant?.id?.toString()

        val jwtBuilder = Jwt.issuer("https://dataturntable.io")
            .subject(user.id.toString())
            .upn(user.email)
            .groups(groups)
            .claim("email", user.email)
            .claim("authorizationVersion", user.authorizationVersion)
            .claim(SESSION_START, sessionStart)
            .expiresIn(BrowserSession.TOKEN_SECONDS)
        if (!tenantId.isNullOrBlank()) {
            jwtBuilder.claim("tenantId", tenantId)
        }

        return jwtBuilder.sign()
    }
    
    /**
     * Implements `generateRandomPassword` for this source unit.
     */
    private fun generateRandomPassword(length: Int): String {
        val upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val lower = "abcdefghijklmnopqrstuvwxyz"
        val digits = "0123456789"
        val special = "!@#\$%^&*"
        
        val password = StringBuilder()
        password.append(upper[secureRandom.nextInt(upper.length)])
        password.append(lower[secureRandom.nextInt(lower.length)])
        password.append(digits[secureRandom.nextInt(digits.length)])
        password.append(special[secureRandom.nextInt(special.length)])
        
        val allChars = upper + lower + digits + special
        for (i in 4 until length) {
            password.append(allChars[secureRandom.nextInt(allChars.length)])
        }
        
        return password.toString().toList().shuffled(secureRandom).joinToString("")
    }
    
    /**
     * Converts a value into the representation required by its caller.
     */
    private fun toUserDto(user: User, tenantContextId: UUID? = null): UserDto {
         val contextTenant = tenantContextId?.takeIf { user.canAccessTenant(it) }?.let { em.find(Tenant::class.java, it) }
         val primaryTenant = contextTenant ?: user.getPrimaryTenant()
         return UserDto(
             id = user.id.toString(),
             email = user.email ?: "",
             firstName = user.firstName,
             lastName = user.lastName,
             tenantId = primaryTenant?.id?.toString(),
             roleName = primaryTenant?.id?.let { user.getMembershipForTenant(it)?.role?.name },
             abilities = user.getAllAbilities(primaryTenant?.id).toList(),
             superadmin = user.isSuperAdmin()
         )
    }
    
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getCurrentUser(email: String): UserDto? {
        val user = User.findByEmail(email) ?: return null
        return toUserDto(user)
    }
    
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getUserFromJwt(): UserDto? {
        val subject = jwt.subject ?: return null
        val userId = try {
            UUID.fromString(subject)
        } catch (e: Exception) {
            return null
        }
        val user = em.find(User::class.java, userId) ?: return null
        val tenantIdFromJwt = parseUuid(jwt.getClaim("tenantId") as? String)
        return toUserDto(user, tenantIdFromJwt)
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseUuid(value: String?): UUID? {
        if (value.isNullOrBlank()) return null
        return try {
            UUID.fromString(value)
        } catch (_: Exception) {
            null
        }
    }
}
