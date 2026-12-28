package com.dataturntable.api

import com.dataturntable.audit.AuditService
import com.dataturntable.auth.ApiKey
import com.dataturntable.auth.User
import com.dataturntable.authorization.AuthorizationGrantService
import com.dataturntable.connectors.Connector
import com.dataturntable.dto.Ability
import com.dataturntable.pipeline.Pipeline
import com.dataturntable.security.AbilityEvaluator
import com.dataturntable.security.IngestAuthorizationService
import com.dataturntable.security.ManagementKeyMechanism
import com.dataturntable.security.SecurityUtils
import com.dataturntable.tenant.Membership
import com.dataturntable.tenant.Tenant
import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.elytron.security.common.BcryptUtil
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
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
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * API keys, shown once when created and stored only as their SHA-256. Managing them needs
 * `secret:manage`.
 *
 * - INGEST: devices and systems that push data (`X-API-Key` on the ingest API and WebSocket). A
 *   key is granted exact pipelines and connectors (`ingest:pipeline:<id>`, `ingest:connector:<id>`).
 * - MANAGEMENT: scripts and services that use the management and data APIs. A key holds an explicit
 *   list of permissions in one tenant, at most those of the person creating it.
 */
@Path("/api/internal/v1/api-keys")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
class ApiKeyResource {
    @Inject lateinit var jwt: JsonWebToken
    @Inject lateinit var em: EntityManager
    @Inject lateinit var audit: AuditService
    @Inject lateinit var ingestAuthorization: IngestAuthorizationService

    @Inject lateinit var grants: AuthorizationGrantService

    private val mapper = ObjectMapper()
    private val random = SecureRandom()

    private fun currentUser(): User? = jwt.subject?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?.let { em.find(User::class.java, it) }

    private fun error(status: Int, message: String) = Response.status(status).entity(mapOf("error" to message)).build()

    private fun authorize(tenantId: UUID): Response? {
        val user = currentUser() ?: return error(401, "Unauthorized")
        if (!SecurityUtils.canAccessTenant(user, tenantId.toString())) return error(403, "Forbidden")
        if (!SecurityUtils.hasAbility(user, tenantId.toString(), "secret:manage")) return error(403, "Insufficient permissions")
        return null
    }

    private fun dto(key: ApiKey): Map<String, Any?> {
        val grants = AbilityEvaluator.parse(key.abilities)
        fun ids(kind: String) = grants.filter { it.startsWith("ingest:$kind:") }.map { it.removePrefix("ingest:$kind:") }
        return mapOf(
            "id" to key.id, "name" to key.name, "kind" to key.kind.name,
            "scopes" to if (key.kind == ApiKey.Kind.MANAGEMENT) grants.sorted() else emptyList(), "pipelineIds" to ids("pipeline"), "connectorIds" to ids("connector"),
            "expiresAt" to key.expiresAt, "lastUsedAt" to key.lastUsedAt, "isActive" to key.isActive,
        )
    }

    @GET
    fun list(@QueryParam("tenantId") tenantId: String?): Response {
        val tid = runCatching { UUID.fromString(tenantId) }.getOrNull() ?: return error(400, "Valid tenantId is required")
        authorize(tid)?.let { return it }
        return Response.ok(em.createQuery("SELECT k FROM ApiKey k WHERE k.tenant.id = :t ORDER BY k.name", ApiKey::class.java)
            .setParameter("t", tid).resultList.map(::dto)).build()
    }

    /**
     * Body: `{"name", "kind"?, "expiresAt"?}` plus `pipelineIds` and `connectorIds` for an INGEST
     * key (the default) or `scopes` for a MANAGEMENT key; the response contains `key` once.
     */
    @POST
    @Transactional
    fun create(@QueryParam("tenantId") tenantId: String?, body: Map<String, Any?>): Response {
        val tid = runCatching { UUID.fromString(tenantId) }.getOrNull() ?: return error(400, "Valid tenantId is required")
        authorize(tid)?.let { return it }
        val name = body["name"]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return error(400, "name is required")
        fun uuids(field: String): List<UUID?> = (body[field] as? List<*>).orEmpty().map { runCatching { UUID.fromString(it.toString()) }.getOrNull() }
        val kind = body["kind"]?.toString()?.let { k -> ApiKey.Kind.entries.find { it.name == k } ?: return error(400, "kind must be INGEST or MANAGEMENT") } ?: ApiKey.Kind.INGEST
        val creator = currentUser() ?: return error(401, "Unauthorized")
        val scopes = (body["scopes"] as? List<*>).orEmpty().map { it.toString() }.distinct()
        if (kind == ApiKey.Kind.MANAGEMENT) {
            // Otherwise a key could outlive its own expiry by creating a successor.
            if (creator.isServiceAccount) return error(403, "A management key cannot create management keys")
            if (scopes.isEmpty()) return error(400, "Select at least one scope")
            scopes.filter { Ability.fromValue(it) == null }.takeIf { it.isNotEmpty() }?.let { return error(400, "Unknown scopes: ${it.joinToString()}") }
            SecurityUtils.notGrantable(creator, tid, scopes).takeIf { it.isNotEmpty() }?.let {
                return error(403, "You cannot grant permissions you do not hold: ${it.joinToString()}")
            }
        }
        val pipelineIds = uuids("pipelineIds").map { it ?: return error(400, "pipelineIds must contain ids") }
        val connectorIds = uuids("connectorIds").map { it ?: return error(400, "connectorIds must contain ids") }
        if (kind == ApiKey.Kind.INGEST && pipelineIds.isEmpty() && connectorIds.isEmpty()) return error(400, "Grant at least one pipeline or connector")
        pipelineIds.forEach { id ->
            if (em.find(Pipeline::class.java, id)?.tenant?.id != tid) return error(400, "Pipeline $id not found in this tenant")
        }
        connectorIds.forEach { id ->
            val connector = em.find(Connector::class.java, id)
            if (connector?.tenant?.id != tid || connector.direction != Connector.Direction.INPUT) return error(400, "Input connector $id not found in this tenant")
        }
        val expiresAt = body["expiresAt"]?.toString()?.takeIf { it.isNotBlank() }?.let {
            runCatching { Instant.parse(it) }.getOrNull() ?: return error(400, "expiresAt must be an ISO-8601 instant")
        }
        if (expiresAt != null && !expiresAt.isAfter(Instant.now())) return error(400, "expiresAt must be in the future")
        val exists = em.createQuery("SELECT COUNT(k) FROM ApiKey k WHERE k.tenant.id = :t AND k.name = :n", java.lang.Long::class.java)
            .setParameter("t", tid).setParameter("n", name).singleResult.toLong() > 0
        if (exists) return error(409, "An API key named '$name' exists")

        val prefix = if (kind == ApiKey.Kind.MANAGEMENT) ManagementKeyMechanism.PREFIX else "dt_"
        val raw = prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val granted = if (kind == ApiKey.Kind.MANAGEMENT) scopes else pipelineIds.map { "ingest:pipeline:$it" } + connectorIds.map { "ingest:connector:$it" }
        val tenant = em.find(Tenant::class.java, tid) ?: return error(404, "Tenant not found")
        val key = ApiKey().apply {
            this.tenant = tenant
            this.kind = kind
            if (kind == ApiKey.Kind.MANAGEMENT) serviceAccount = serviceAccount(name, tenant, scopes, expiresAt)
            this.name = name
            keyHash = IngestAuthorizationService.sha256(raw)
            abilities = mapper.writeValueAsString(granted)
            this.expiresAt = expiresAt
        }
        em.persist(key)
        em.flush()
        audit.record(creator.id, tid, "apikey.created", "api_key", key.id.toString(), mapOf("name" to name, "kind" to kind.name, "grants" to granted, "expiresAt" to expiresAt))
        return Response.status(201).entity(dto(key) + ("key" to raw)).build()
    }

    /** The identity a management key acts as: no password anybody knows, and only the key's scopes. */
    private fun serviceAccount(name: String, tenant: Tenant, scopes: List<String>, expiresAt: Instant?): User {
        val account = User().apply {
            // The audit trail shows this address as the actor. RFC 2606 reserves `.invalid`.
            email = "${name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60)}.${UUID.randomUUID().toString().take(8)}@api-key.invalid"
            passwordHash = BcryptUtil.bcryptHash(Base64.getEncoder().encodeToString(ByteArray(32).also(random::nextBytes)))
            firstName = name
            isServiceAccount = true
        }
        em.persist(account)
        val membership = Membership().apply {
            authUser = account
            this.tenant = tenant
            abilities = mapper.writeValueAsString(scopes)
            validUntil = expiresAt
        }
        em.persist(membership)
        grants.replaceMembershipAbilities(membership, scopes)
        account.memberships.add(membership)
        return account
    }

    /**
     * Revokes a key. A management key is refused from the next request on; ingest refuses a key
     * at once on this instance and within 30 s on the others.
     */
    @DELETE
    @Path("/{id}")
    @Transactional
    fun revoke(@PathParam("id") id: String): Response {
        val key = runCatching { UUID.fromString(id) }.getOrNull()?.let { em.find(ApiKey::class.java, it) } ?: return error(404, "API key not found")
        authorize(key.tenant!!.id!!)?.let { return it }
        key.isActive = false
        key.serviceAccount?.let { it.isActive = false; it.authorizationVersion++ }
        em.flush()
        audit.record(currentUser()?.id, key.tenant?.id, "apikey.revoked", "api_key", key.id.toString(), mapOf("name" to key.name))
        ingestAuthorization.forget(key.keyHash!!)
        return Response.noContent().build()
    }
}
