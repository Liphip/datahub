package com.dataturntable.api

import com.dataturntable.audit.AuditService
import com.dataturntable.auth.User
import com.dataturntable.connectors.AfterCommit
import com.dataturntable.connectors.ConnectionGrant
import com.dataturntable.connectors.ConnectionRequest
import com.dataturntable.connectors.ConnectionScope
import com.dataturntable.connectors.ConnectionService
import com.dataturntable.connectors.Connector
import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.Connector.Direction
import com.dataturntable.connectors.ConnectorDestinations
import com.dataturntable.connectors.ConnectorSecretReferences
import com.dataturntable.connectors.ExternalConnection
import com.dataturntable.connectors.mqtt.MqttConnectionManager
import com.dataturntable.connectors.polling.ConnectorPollingService
import com.dataturntable.connectors.websocket.WebSocketConnectionManager
import com.dataturntable.security.SecurityUtils
import com.dataturntable.tenant.Tenant
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
import jakarta.ws.rs.*
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant
import java.util.UUID

/**
 * Connections to external systems (CON-09 to CON-11). System administrators own endpoints and
 * credentials and grant their use to tenants; tenants see what they may use, never the settings,
 * and can ask for more.
 */
@Path("/api/internal/v1/connections")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
class ConnectionResource {
    @Inject lateinit var jwt: JsonWebToken
    @Inject lateinit var em: EntityManager
    @Inject lateinit var audit: AuditService
    @Inject lateinit var connections: ConnectionService
    @Inject lateinit var destinations: ConnectorDestinations
    @Inject lateinit var afterCommit: AfterCommit
    @Inject lateinit var mqtt: MqttConnectionManager
    @Inject lateinit var webSocket: WebSocketConnectionManager
    @Inject lateinit var polling: ConnectorPollingService

    @ConfigProperty(name = "dataturntable.connectors.require-connection", defaultValue = "false")
    var requireConnection: Boolean = false

    private class Refused(val response: Response) : RuntimeException(null, null, false, false)

    private fun refuse(status: Int, message: String): Nothing = throw Refused(Response.status(status).entity(mapOf("error" to message)).build())

    private fun answer(block: (User) -> Response): Response {
        val user = jwt.subject?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { em.find(User::class.java, it) }
            ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        return try { block(user) } catch (e: Refused) { e.response } catch (e: IllegalArgumentException) {
            Response.status(400).entity(mapOf("error" to e.message)).build()
        }
    }

    private fun asSystemAdministrator(block: (User) -> Response) = answer { user ->
        if (!user.isSuperAdmin()) refuse(403, "Platform administrator access required")
        block(user)
    }

    private fun uuid(raw: Any?, what: String): UUID = runCatching { UUID.fromString(raw?.toString()) }.getOrNull() ?: refuse(400, "Valid $what is required")
    private fun connection(id: String): ExternalConnection = em.find(ExternalConnection::class.java, uuid(id, "connection id")) ?: refuse(404, "Connection not found")
    private fun tenant(id: Any?): Tenant = em.find(Tenant::class.java, uuid(id, "tenantId")) ?: refuse(404, "Tenant not found")
    private fun text(body: Map<String, Any?>, key: String, max: Int): String? = body[key]?.toString()?.trim()?.ifEmpty { null }
        ?.also { if (it.length > max) refuse(400, "$key is limited to $max characters") }

    private fun requireAbility(user: User, tenantId: UUID, ability: String) {
        if (!SecurityUtils.canAccessTenant(user, tenantId.toString())) refuse(403, "Forbidden")
        if (!SecurityUtils.hasAbility(user, tenantId.toString(), ability)) refuse(403, "Insufficient permissions")
    }

    private fun type(raw: Any?): ConnectorType = ConnectionScope.TYPES.firstOrNull { it.name == raw?.toString()?.uppercase() }
        ?: refuse(400, "connectorType must be one of ${ConnectionScope.TYPES.joinToString()}")

    private fun instant(raw: Any?, key: String): Instant? = raw?.toString()?.trim()?.ifEmpty { null }
        ?.let { runCatching { Instant.parse(it) }.getOrNull() ?: refuse(400, "$key must be an ISO-8601 time") }

    // ── Connections (system administrators) ──────────────────────────────────

    /** Credentials are never returned, only which ones are stored. */
    private fun dto(connection: ExternalConnection): Map<String, Any?> {
        val config = connections.config(connection)
        return mapOf(
            "id" to connection.id, "name" to connection.name, "connectorType" to connection.connectorType, "description" to connection.description,
            "isActive" to connection.isActive, "createdAt" to connection.createdAt, "updatedAt" to connection.updatedAt,
            "config" to config.filterKeys { !ConnectorSecretReferences.isCredential(it) },
            "storedSecrets" to config.keys.filter(ConnectorSecretReferences::isCredential).sorted(),
            "connectorCount" to users(connection).size,
            "grants" to em.createQuery("SELECT g FROM ConnectionGrant g JOIN FETCH g.tenant WHERE g.connection = :c ORDER BY g.tenant.name", ConnectionGrant::class.java)
                .setParameter("c", connection).resultList.map(::dto),
        )
    }

    private fun dto(grant: ConnectionGrant) = mapOf(
        "tenantId" to grant.tenant.id, "tenantName" to grant.tenant.name, "scopePrefix" to grant.scopePrefix, "direction" to grant.direction,
        "validFrom" to grant.validFrom, "validUntil" to grant.validUntil, "isValid" to grant.isValidAt(Instant.now()),
    )

    private fun users(connection: ExternalConnection, tenantId: UUID? = null): List<Connector> =
        em.createQuery("SELECT c FROM Connector c WHERE c.connectionId = :c", Connector::class.java).setParameter("c", connection.id).resultList
            .filter { tenantId == null || it.tenant?.id == tenantId }

    /** Running connectors pick the change up now; on other instances the periodic check does. */
    private fun refresh(connectors: List<Connector>) {
        val targets = connectors.map { it.id!! to it.connectorType }
        afterCommit.run {
            targets.forEach { (id, type) ->
                when (type) {
                    ConnectorType.MQTT -> mqtt.refreshConnector(id)
                    ConnectorType.WEBSOCKET -> webSocket.refreshConnector(id)
                    else -> polling.onConnectorChanged(id)
                }
            }
        }
    }

    @GET
    fun list(): Response = asSystemAdministrator {
        Response.ok(em.createQuery("SELECT c FROM ExternalConnection c ORDER BY c.name", ExternalConnection::class.java).resultList.map(::dto)).build()
    }

    /** Per type, the settings that belong to the connector of a tenant; the others belong to the connection. */
    @GET
    @Path("/types")
    fun types(): Response = asSystemAdministrator {
        Response.ok(ConnectionScope.TYPES.associate { it.name to ConnectionScope.tenantFields(it).sorted() }).build()
    }

    /** New values win; a credential that is empty or missing keeps its stored value, null removes it. */
    private fun mergedConfig(raw: Any?, stored: Map<String, Any?>): Map<String, Any?> {
        val given = (raw as? Map<*, *> ?: refuse(400, "config must be a JSON object")).entries.associate { it.key.toString() to it.value }
        if ("secretRefs" in given) refuse(400, "A connection holds its credentials itself; secretRefs belong to a tenant")
        val kept = stored.filterKeys { ConnectorSecretReferences.isCredential(it) && (it !in given || given[it]?.toString()?.isBlank() == true) }
        return given.filterValues { it != null && it.toString().isNotBlank() } + kept
    }

    private fun checkConfig(type: ConnectorType, config: Map<String, Any?>) {
        val required = when (type) {
            ConnectorType.MQTT -> listOf("broker")
            ConnectorType.REST -> listOf("baseUrl")
            ConnectorType.WEBSOCKET -> listOf("url")
            ConnectorType.S3 -> listOf("bucket")
            ConnectorType.ICEBERG -> listOf("catalogUri")
            ConnectorType.JDBC -> listOf("engine", "host")
            else -> listOf("host")
        }
        required.filter { it !in config }.takeIf { it.isNotEmpty() }?.let { refuse(400, "Missing settings: ${it.joinToString()}") }
        if (type == ConnectorType.MQTT && '@' in config["broker"].toString()) refuse(400, "The broker URL must not contain credentials")
        // Direction OUTPUT: settings of the input belong to the connector.
        destinations.error(type, Direction.OUTPUT, config)?.let { refuse(400, it) }
    }

    @POST
    @Transactional
    fun create(body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        val name = text(body, "name", 120) ?: refuse(400, "name is required")
        requireFreeName(name, null)
        val type = type(body["connectorType"])
        val config = mergedConfig(body["config"], emptyMap())
        checkConfig(type, config)
        val connection = ExternalConnection().apply {
            this.name = name; connectorType = type; this.config = connections.seal(config); description = text(body, "description", 500); createdBy = user.id
        }
        em.persist(connection)
        audited(user, null, "connection.created", connection, mapOf("connectorType" to type.name))
        Response.status(201).entity(dto(connection)).build()
    }

    private fun requireFreeName(name: String, self: UUID?) {
        val taken = em.createQuery("SELECT c.id FROM ExternalConnection c WHERE LOWER(c.name) = :n", UUID::class.java).setParameter("n", name.lowercase()).resultList
        if (taken.any { it != self }) refuse(409, "A connection with this name exists")
    }

    private fun audited(user: User, tenantId: UUID?, action: String, connection: ExternalConnection, details: Map<String, Any?> = emptyMap()) =
        audit.record(user.id, tenantId, action, "connection", connection.id.toString(), mapOf("outcome" to "succeeded", "name" to connection.name) + details)

    @PATCH
    @Path("/{id}")
    @Transactional
    fun update(@PathParam("id") id: String, body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        val connection = connection(id)
        if ("connectorType" in body && type(body["connectorType"]) != connection.connectorType) refuse(400, "The type of a connection cannot be changed")
        if ("name" in body) connection.name = (text(body, "name", 120) ?: refuse(400, "name is required")).also { requireFreeName(it, connection.id) }
        if ("description" in body) connection.description = text(body, "description", 500)
        (body["isActive"] as? Boolean)?.let { connection.isActive = it }
        val stored = connections.config(connection)
        val changed = if ("config" in body) {
            val config = mergedConfig(body["config"], stored)
            checkConfig(connection.connectorType, config)
            connection.config = connections.seal(config)
            (config.keys + stored.keys).filter { config[it] != stored[it] }.sorted()
        } else emptyList()
        connection.updatedAt = Instant.now()
        refresh(users(connection))
        audited(user, null, "connection.updated", connection, mapOf("changed" to (body.keys - "config").sorted(), "changedSettings" to changed, "isActive" to connection.isActive))
        Response.ok(dto(connection)).build()
    }

    @DELETE
    @Path("/{id}")
    @Transactional
    fun delete(@PathParam("id") id: String): Response = asSystemAdministrator { user ->
        val connection = connection(id)
        val used = users(connection)
        if (used.isNotEmpty()) refuse(409, "The connection is used by ${used.size} connector(s)")
        audited(user, null, "connection.deleted", connection)
        em.remove(connection)
        Response.noContent().build()
    }

    /** MQTT: signs in. Other types: opens a TCP connection; the test of a connector also signs in. */
    @POST
    @Path("/{id}/test")
    @Consumes(MediaType.WILDCARD)
    fun test(@PathParam("id") id: String): Response = asSystemAdministrator {
        val connection = connection(id)
        val config = connections.config(connection)
        val (ok, message) = if (connection.connectorType == ConnectorType.MQTT) mqtt.testBrokerConnection(config) else reach(connection.connectorType, config)
        Response.ok(mapOf("ok" to ok, "message" to message)).build()
    }

    private fun reach(type: ConnectorType, config: Map<String, Any?>): Pair<Boolean, String> {
        val uri = listOf("baseUrl", "url", "endpoint", "catalogUri").firstNotNullOfOrNull { config[it]?.toString() }?.let { java.net.URI(it) }
        val host = uri?.host ?: config["host"]?.toString() ?: return true to "Nothing to reach: the service's default address is used"
        val port = uri?.let { u -> u.port.takeIf { it > 0 } ?: if (u.scheme in setOf("http", "ws")) 80 else 443 }
            ?: config["port"]?.toString()?.toIntOrNull()
            ?: when (type) {
                ConnectorType.FTP -> 21
                ConnectorType.SFTP -> 22
                ConnectorType.EMAIL -> if (config["tls"] == "starttls") 143 else 993
                else -> com.dataturntable.connectors.lakehouse.JdbcEngines.require(config["engine"].toString()).port
            }
        destinations.error(type, Direction.OUTPUT, config)?.let { return false to it }
        return try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 5_000) }
            true to "$host:$port is reachable. The credentials are checked by the test of a connector."
        } catch (e: java.io.IOException) {
            false to "$host:$port is not reachable: ${e.message}"
        }
    }

    // ── Grants (system administrators) ───────────────────────────────────────

    private fun applyGrant(user: User, connection: ExternalConnection, tenant: Tenant, body: Map<String, Any?>) {
        val existing = connections.grant(connection.id!!, tenant.id!!)
        val grant = existing ?: ConnectionGrant().apply { this.connection = connection; this.tenant = tenant; grantedBy = user.id }
        val from = instant(body["validFrom"], "validFrom"); val until = instant(body["validUntil"], "validUntil")
        if (from != null && until != null && !from.isBefore(until)) refuse(400, "validUntil must be after validFrom")
        grant.scopePrefix = ConnectionScope.normalizePrefix(connection.connectorType, text(body, "scopePrefix", 500))
        grant.direction = text(body, "direction", 10)?.let { raw -> Direction.entries.firstOrNull { it.name == raw.uppercase() } ?: refuse(400, "direction must be INPUT, OUTPUT or empty") }
        grant.validFrom = from; grant.validUntil = until; grant.updatedAt = Instant.now()
        if (existing == null) em.persist(grant)
        refresh(users(connection, tenant.id))
        audited(user, tenant.id, if (existing == null) "connection.granted" else "connection.grant.updated", connection,
            mapOf("scopePrefix" to grant.scopePrefix, "direction" to grant.direction?.name, "validFrom" to from, "validUntil" to until))
    }

    /** Creates or replaces the tenant's grant: `{"scopePrefix", "direction", "validFrom", "validUntil"}`, all optional. */
    @PUT
    @Path("/{id}/grants/{tenantId}")
    @Transactional
    fun grant(@PathParam("id") id: String, @PathParam("tenantId") tenantId: String, body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        val connection = connection(id)
        applyGrant(user, connection, tenant(tenantId), body)
        em.flush()
        Response.ok(dto(connection)).build()
    }

    /** Ends the access at once. The tenant's connectors stay, but do not run any more. */
    @DELETE
    @Path("/{id}/grants/{tenantId}")
    @Transactional
    fun revoke(@PathParam("id") id: String, @PathParam("tenantId") tenantId: String): Response = asSystemAdministrator { user ->
        val connection = connection(id)
        val grant = connections.grant(connection.id!!, uuid(tenantId, "tenantId")) ?: refuse(404, "Grant not found")
        val affected = users(connection, grant.tenant.id)
        audited(user, grant.tenant.id, "connection.revoked", connection, mapOf("affectedConnectors" to affected.size))
        em.remove(grant)
        refresh(affected)
        Response.noContent().build()
    }

    // ── What a tenant may use ────────────────────────────────────────────────

    /** Names of the settings the connection fixes, not their values. */
    @GET
    @Path("/granted")
    fun granted(@QueryParam("tenantId") tenantId: String?): Response = answer { user ->
        val tid = uuid(tenantId, "tenantId")
        requireAbility(user, tid, "connector:read")
        val now = Instant.now()
        Response.ok(mapOf("required" to requireConnection, "items" to em.createQuery(
            "SELECT g FROM ConnectionGrant g JOIN FETCH g.connection c WHERE g.tenant.id = :t ORDER BY c.name", ConnectionGrant::class.java)
            .setParameter("t", tid).resultList.map { g ->
                mapOf("id" to g.connection.id, "name" to g.connection.name, "connectorType" to g.connection.connectorType, "description" to g.connection.description,
                    "scopePrefix" to g.scopePrefix, "direction" to g.direction, "validFrom" to g.validFrom, "validUntil" to g.validUntil,
                    "isUsable" to (g.connection.isActive && g.isValidAt(now)),
                    "tenantFields" to (ConnectionScope.tenantFields(g.connection.connectorType) - connections.config(g.connection).keys).sorted())
            })).build()
    }

    // ── Requests ─────────────────────────────────────────────────────────────

    private fun dto(r: ConnectionRequest) = mapOf(
        "id" to r.id, "tenantId" to r.tenant.id, "tenantName" to r.tenant.name, "connectorType" to r.connectorType, "subject" to r.subject, "details" to r.details,
        "status" to r.status, "answer" to r.answer, "createdAt" to r.createdAt, "processedAt" to r.processedAt,
        "requestedBy" to r.requestedBy?.let { em.find(User::class.java, it)?.email },
        "connectionName" to r.connectionId?.let { em.find(ExternalConnection::class.java, it)?.name },
    )

    private fun auditRequest(user: User, request: ConnectionRequest, action: String, details: Map<String, Any?> = emptyMap()) =
        audit.record(user.id, request.tenant.id, action, "connection_request", request.id.toString(),
            mapOf("outcome" to "succeeded", "subject" to request.subject, "connectorType" to request.connectorType.name) + details)

    /** With a tenant: that tenant's requests. Without: those of all tenants, for system administrators. */
    @GET
    @Path("/requests")
    fun requests(@QueryParam("tenantId") tenantId: String?, @QueryParam("status") status: String?): Response = answer { user ->
        val tid = tenantId?.ifBlank { null }?.let { uuid(it, "tenantId") }
        if (tid != null) requireAbility(user, tid, "connector:read") else if (!user.isSuperAdmin()) refuse(403, "Platform administrator access required")
        val wanted = status?.ifBlank { null }?.let { s -> ConnectionRequest.Status.entries.firstOrNull { it.name == s.uppercase() } ?: refuse(400, "Invalid status") }
        val query = em.createQuery("SELECT r FROM ConnectionRequest r JOIN FETCH r.tenant WHERE 1 = 1" + (if (tid != null) " AND r.tenant.id = :t" else "") +
            (if (wanted != null) " AND r.status = :s" else "") + " ORDER BY r.createdAt DESC", ConnectionRequest::class.java)
        if (tid != null) query.setParameter("t", tid)
        if (wanted != null) query.setParameter("s", wanted)
        Response.ok(query.setMaxResults(200).resultList.map(::dto)).build()
    }

    @POST
    @Path("/requests")
    @Transactional
    fun request(@QueryParam("tenantId") tenantId: String?, body: Map<String, Any?>): Response = answer { user ->
        val tenant = tenant(tenantId)
        requireAbility(user, tenant.id!!, "tenant:manage")
        val request = ConnectionRequest().apply {
            this.tenant = tenant; connectorType = type(body["connectorType"]); requestedBy = user.id
            subject = text(body, "subject", 120) ?: refuse(400, "subject is required")
            details = text(body, "details", 4000) ?: refuse(400, "details is required")
        }
        em.persist(request)
        auditRequest(user, request, "connection.requested")
        Response.status(201).entity(dto(request)).build()
    }

    private fun openRequest(id: String): ConnectionRequest {
        val request = em.find(ConnectionRequest::class.java, uuid(id, "request id"), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE) ?: refuse(404, "Request not found")
        if (request.status != ConnectionRequest.Status.OPEN) refuse(409, "The request is already ${request.status.name.lowercase()}")
        return request
    }

    private fun close(user: User, request: ConnectionRequest, status: ConnectionRequest.Status, answer: String?) {
        request.status = status; request.answer = answer; request.processedBy = user.id; request.processedAt = Instant.now()
    }

    /** Body: the fields of a grant plus `connectionId` and an optional `answer`. */
    @POST
    @Path("/requests/{id}/grant")
    @Transactional
    fun grantRequest(@PathParam("id") id: String, body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        val request = openRequest(id)
        val connection = connection(body["connectionId"]?.toString().orEmpty())
        if (connection.connectorType != request.connectorType) refuse(400, "The request is for ${request.connectorType}, the connection is ${connection.connectorType}")
        applyGrant(user, connection, request.tenant, body)
        close(user, request, ConnectionRequest.Status.GRANTED, text(body, "answer", 4000))
        request.connectionId = connection.id
        auditRequest(user, request, "connection.request.granted", mapOf("connectionId" to connection.id))
        Response.ok(dto(request)).build()
    }

    @POST
    @Path("/requests/{id}/reject")
    @Transactional
    fun rejectRequest(@PathParam("id") id: String, body: Map<String, Any?>): Response = asSystemAdministrator { user ->
        val request = openRequest(id)
        close(user, request, ConnectionRequest.Status.REJECTED, text(body, "answer", 4000) ?: refuse(400, "answer is required: the tenant sees it as the reason"))
        auditRequest(user, request, "connection.request.rejected")
        Response.ok(dto(request)).build()
    }

    @POST
    @Path("/requests/{id}/withdraw")
    @Consumes(MediaType.WILDCARD)
    @Transactional
    fun withdrawRequest(@PathParam("id") id: String): Response = answer { user ->
        val request = em.find(ConnectionRequest::class.java, uuid(id, "request id")) ?: refuse(404, "Request not found")
        requireAbility(user, request.tenant.id!!, "tenant:manage")
        close(user, openRequest(id), ConnectionRequest.Status.WITHDRAWN, null)
        auditRequest(user, request, "connection.request.withdrawn")
        Response.ok(dto(request)).build()
    }
}
