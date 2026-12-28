package com.dataturntable.api

import com.dataturntable.connectors.inbox.INBOX_TYPES
import com.dataturntable.connectors.lakehouse.BATCH_TYPES
import com.dataturntable.connectors.lakehouse.ConnectorBatchWriter
import com.dataturntable.connectors.lakehouse.LakehouseConfig
import com.dataturntable.connectors.ConnectionScope
import com.dataturntable.connectors.ConnectionService
import com.dataturntable.connectors.ConnectionUnavailableException
import com.dataturntable.connectors.ConnectorDestinations
import com.dataturntable.connectors.ExternalConnection
import com.dataturntable.connectors.inbox.InboxPoller
import com.dataturntable.connectors.AfterCommit
import com.dataturntable.connectors.Connector
import com.dataturntable.audit.AuditService
import com.dataturntable.connectors.ConnectorRevision
import com.dataturntable.connectors.Connector.Direction
import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.BrokerCredential
import com.dataturntable.connectors.ConnectorStatusService
import com.dataturntable.connectors.ConnectorLeaseService
import com.dataturntable.connectors.ConnectorRuntimeLease
import com.dataturntable.connectors.mqtt.BrokerUserProvisioner
import com.dataturntable.connectors.mqtt.MqttConnectionManager
import com.dataturntable.connectors.polling.ConnectorPollingService
import com.dataturntable.connectors.websocket.WebSocketConnectionManager
import com.dataturntable.pipeline.Pipeline
import com.dataturntable.pipeline.PipelineRun
import com.dataturntable.tenant.Tenant
import com.fasterxml.jackson.databind.ObjectMapper
import com.dataturntable.auth.User
import com.dataturntable.security.SecurityUtils
import com.dataturntable.security.EncryptionUtils
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import jakarta.ws.rs.*
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

@Path("/api/internal/v1/connectors")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
/**
 * Defines the class `ConnectorResource`, the contract implemented by this source unit.
 */
class ConnectorResource {
    
    @Inject
    lateinit var jwt: JsonWebToken

    @PersistenceContext
    lateinit var em: EntityManager

    @ConfigProperty(name = "dataturntable.mqtt.integrated.internal-broker-url", defaultValue = "mqtt://mosquitto:1883")
    lateinit var mqttInternalBrokerUrl: String

    @ConfigProperty(name = "dataturntable.mqtt.integrated.external-broker-url", defaultValue = "mqtt://localhost:1883")
    lateinit var mqttExternalBrokerUrl: String

    @ConfigProperty(name = "dataturntable.mqtt.integrated.websocket-url", defaultValue = "ws://localhost:9001")
    lateinit var mqttWebsocketUrl: String

    @Inject
    lateinit var mqttConnectionManager: MqttConnectionManager

    @Inject
    lateinit var inboxPoller: InboxPoller

    @Inject
    lateinit var batchWriter: ConnectorBatchWriter

    @Inject
    lateinit var connectorRuntime: com.dataturntable.connectors.ConnectorRuntimeService

    @Inject
    lateinit var afterCommit: AfterCommit

    @Inject
    lateinit var webSocketConnectionManager: WebSocketConnectionManager

    @Inject
    lateinit var connectorPollingService: ConnectorPollingService

    @Inject
    lateinit var connectorStatusService: ConnectorStatusService

    @Inject
    lateinit var connectorLeaseService: ConnectorLeaseService

    @Inject
    lateinit var audit: AuditService

    @Inject
    lateinit var destinations: ConnectorDestinations

    @Inject
    lateinit var connections: ConnectionService

    /** CON-09: tenants may only use granted connections, not endpoints and credentials of their own. */
    @ConfigProperty(name = "dataturntable.connectors.require-connection", defaultValue = "false")
    var requireConnection: Boolean = false

    @Inject
    lateinit var transactions: jakarta.transaction.TransactionManager

    /** Refuses a change that was already applied to the managed entity. */
    private fun rollback(response: Response): Response {
        transactions.setRollbackOnly()
        return response
    }

    @Inject
    lateinit var brokerUsers: BrokerUserProvisioner

    @ConfigProperty(name = "dataturntable.mqtt.integrated.tenant-topic-prefix", defaultValue = "tenants/{tenantId}")
    lateinit var mqttTenantTopicPrefix: String

    /**
     * The bundled broker has one topic tree for all tenants. A tenant chooses topics below its own
     * prefix; any other topic, such as a fixed one of a device, is assigned by a system administrator.
     */
    private fun topicProblem(topics: List<String>, assigned: List<String>, tenantId: String, user: User?): Response? {
        fun refuse(status: Int, message: String) = Response.status(status).entity(mapOf("error" to message)).build()
        topics.firstOrNull { !BrokerUserProvisioner.isValidTopic(it) }?.let { return refuse(400, "'$it' is not a valid topic filter") }
        if (user?.isSuperAdmin() == true) return null
        val prefix = mqttTenantTopicPrefix.replace("{tenantId}", tenantId)
        val outside = topics.firstOrNull { it !in assigned && !ConnectionScope.topicAllowed(prefix, it) } ?: return null
        return refuse(403, "'$outside' is outside $prefix/; a system administrator can assign other topics")
    }

    /** Connector types that must NOT have pollingEnabled=true (push-based). */
    private val PUSH_ONLY_TYPES = setOf(ConnectorType.MQTT, ConnectorType.WEBSOCKET, ConnectorType.UDP)

    private val objectMapper = com.dataturntable.json.JsonObjectMappers.create()

    /**
     * Retrieves or enumerates the requested state.
     */
    private fun getCurrentUser(): User? {
        val subject = jwt.subject ?: return null
        val userId = try { UUID.fromString(subject) } catch (_: Exception) { return null }
        return em.find(User::class.java, userId)
    }
    
    /**
     * Retrieves or enumerates the requested state.
     */
    private fun getTenantIdFromToken(): String? {
        val tid = jwt.getClaim("tenantId") as? String
        return if (tid.isNullOrBlank()) null else tid
    }

    /**
     * When the frontend sends back a config map, fields masked as "********" (or blanked-out
     * password fields) mean "user didn't change this — keep the stored value".
     * Restores those fields from the currently-stored (decrypted) config so we never
     * overwrite a real secret with a mask placeholder or an empty string.
     *
     * Blank-preservation only applies to fields whose key is a known sensitive name
     * (contains "password", "secret", "token", "key") — non-sensitive empty strings
     * are stored as-is so they can legitimately be cleared.
     */
    private fun restoreMaskedFields(incoming: Map<*, *>, existing: Map<String, Any?>): Map<String, Any?> {
        val sensitiveFragments = listOf("password", "secret", "token", "apikey", "api_key", "key")
        return incoming.entries.associate { (k, v) ->
            val key = k?.toString() ?: ""
            val lowerKey = key.lowercase()
            val isSensitive = sensitiveFragments.any { lowerKey.contains(it) }
            val restored = when {
                v == "********"                           -> existing[key]   // always restore mask placeholder
                isSensitive && v is String && v.isEmpty() -> existing[key]   // restore if sensitive field cleared
                else                                      -> v               // new value provided — use it
            }
            key to restored
        }
    }

    /**
     * Implements `maskConnectorConfig` for this source unit.
     */
    private fun maskConnectorConfig(rawConfig: Map<*, *>): Map<String, Any?> {
        val sensitiveFragments = listOf("password", "secret", "token", "apikey", "api_key", "key")
        val result = mutableMapOf<String, Any?>()
        rawConfig.forEach { (k, v) ->
            val key = k?.toString() ?: return@forEach
            val lowerKey = key.lowercase()
            // Names of a key, not the key: hiding them only makes the form unreadable.
            val isSensitive = key != "accessKeyId" && key != "hostKeyFingerprint" && sensitiveFragments.any { lowerKey.contains(it) }
            result[key] = when {
                key == "secretRefs" -> if (com.dataturntable.connectors.ConnectorSecretReferences.validationError(v) == null) v else "********"
                isSensitive && v is String && v.isNotEmpty() -> "********"
                isSensitive && v != null -> "********"
                v is Map<*, *> -> maskConnectorConfig(v)
                v is List<*> -> v.map { item ->
                    when (item) {
                        is Map<*, *> -> maskConnectorConfig(item)
                        else -> item
                    }
                }
                else -> v
            }
        }
        return result
    }

    /**
     * Connector credentials must be represented by `secretRefs`, never persisted inline —
     * matches the AlertResource channel-config convention. Applies to create and update so a
     * legacy embedded password/apiKey/token cannot be introduced or reintroduced through either
     * path; existing connectors written before this check remain readable and are only
     * revalidated if their config is edited again.
     */
    private fun validateConnectorConfig(value: Any?): String? {
        // The root must be a JSON object. A scalar root - notably a JSON *string* holding the
        // config - reaches the `else -> null` branch of the walk below and skips it entirely, which
        // silently bypassed this check and let a plaintext password be persisted. Scalars nested
        // *inside* a config ("port": 22) stay legal; only the root shape is constrained.
        if (value != null && value !is Map<*, *>) {
            return "Connector config must be a JSON object"
        }
        fun validate(node: Any?, insideSecretRefs: Boolean = false): String? = when (node) {
            is Map<*, *> -> node.entries.firstNotNullOfOrNull { (rawKey, child) ->
                val key = rawKey?.toString()?.replace(Regex("[^A-Za-z0-9]"), "")?.lowercase().orEmpty()
                when {
                    key == "secretrefs" -> com.dataturntable.connectors.ConnectorSecretReferences.validationError(child)
                    !insideSecretRefs && com.dataturntable.connectors.ConnectorSecretReferences.isCredential(key) -> "Connector credentials must use secretRefs"
                    else -> validate(child, insideSecretRefs)
                }
            }
            is Collection<*> -> node.firstNotNullOfOrNull { validate(it, insideSecretRefs) }
            else -> null
        }
        return validate(value)
    }

    /**
     * Implements `stripSensitiveConfig` for this source unit.
     */
    private fun stripSensitiveConfig(raw: Any?): Any? {
        val sensitiveFragments = listOf("password", "secret", "token", "apikey", "api_key", "key")
        return when (raw) {
            is Map<*, *> -> raw.entries
                .filterNot { (k, _) ->
                    val key = k?.toString()?.lowercase() ?: return@filterNot false
                    sensitiveFragments.any { key.contains(it) }
                }
                .associate { (k, v) ->
                    (k?.toString() ?: "") to stripSensitiveConfig(v)
                }
                .filterKeys { it.isNotBlank() }
            is List<*> -> raw.map { stripSensitiveConfig(it) }
            else -> raw
        }
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseConnectorType(type: String): ConnectorType? {
        return try {
            ConnectorType.valueOf(type.uppercase())
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseDirection(direction: String): Direction? {
        return try {
            Direction.valueOf(direction.uppercase())
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseUuid(value: String): UUID? {
        return try {
            UUID.fromString(value)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Evaluates the named capability or state predicate.
     */
    private fun canReadConnector(currentUser: User?, tenantId: String): Boolean {
        if (currentUser == null) return false
        if (!SecurityUtils.canAccessTenant(currentUser, tenantId)) return false
        return SecurityUtils.hasAbility(currentUser, tenantId, "connector:read")
    }

    /**
     * Evaluates the named capability or state predicate.
     */
    private fun canWriteConnector(currentUser: User?, tenantId: String): Boolean {
        if (currentUser == null) return false
        if (!SecurityUtils.canAccessTenant(currentUser, tenantId)) return false
        return SecurityUtils.hasAbility(currentUser, tenantId, "connector:write")
    }

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun connectorToMap(connector: Connector, pipelineReferenceCount: Int? = null): Map<String, Any?> {
        val decrypted = EncryptionUtils.decrypt(connector.config ?: "{}")
        val configValue = try {
            val parsed = objectMapper.readValue(decrypted, Map::class.java)
            maskConnectorConfig(parsed)
        } catch (_: Exception) {
            emptyMap<String, Any>()
        }
        return mapOf(
            "id" to connector.id,
            "name" to connector.name,
            "connectorType" to connector.connectorType?.name,
            "direction" to connector.direction?.name,
            "config" to configValue,
            "connectionId" to connector.connectionId,
            "pollingEnabled" to connector.pollingEnabled,
            "pollingIntervalSeconds" to connector.pollingIntervalSeconds,
            "description" to connector.description,
            "isActive" to connector.isActive,
            "pipelineReferenceCount" to pipelineReferenceCount,
            "createdAt" to connector.createdAt?.toString()
        )
    }

    /**
     * Evaluates the named capability or state predicate.
     */
    private fun canManageBrokerCredentials(currentUser: User?, tenantId: String): Boolean {
        if (currentUser == null) return false
        if (!SecurityUtils.canAccessTenant(currentUser, tenantId)) return false
        return currentUser.isSuperAdmin() || SecurityUtils.hasAbility(currentUser, tenantId, "tenant:manage")
    }

    /**
     * Evaluates the named capability or state predicate.
     */
    private fun canReadBrokerCredentials(currentUser: User?, tenantId: String): Boolean {
        if (currentUser == null) return false
        if (!SecurityUtils.canAccessTenant(currentUser, tenantId)) return false
        return SecurityUtils.hasAbility(currentUser, tenantId, "connector:read")
    }

    /**
     * Implements `mqttTopicMatches` for this source unit.
     */
    private fun mqttTopicMatches(pattern: String, topic: String): Boolean {
        val regex = pattern
            .replace("+", "[^/]+")
            .replace("#", ".*")
        return Regex("^$regex$").matches(topic)
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun validateMqttCredentialBinding(
        tenantUuid: UUID,
        configMap: Map<*, *>
    ): Response? {
        val credentialIdRaw = configMap["brokerCredentialId"]?.toString()?.trim()
        if (credentialIdRaw.isNullOrBlank()) return null
        val credentialId = parseUuid(credentialIdRaw)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid brokerCredentialId")).build()
        val credential = em.find(BrokerCredential::class.java, credentialId)
            ?: return Response.status(400).entity(mapOf("error" to "Broker credential not found")).build()
        if (credential.tenant?.id != tenantUuid) {
            return Response.status(403).entity(mapOf("error" to "Broker credential does not belong to tenant")).build()
        }
        if (!credential.isActive) {
            return Response.status(400).entity(mapOf("error" to "Broker credential is inactive")).build()
        }

        val topic = configMap["topic"]?.toString()?.trim()
        if (!topic.isNullOrBlank()) {
            val allowedTopics = try {
                objectMapper.readValue(credential.allowedTopics, List::class.java).map { it.toString() }
            } catch (_: Exception) {
                emptyList<String>()
            }
            if (allowedTopics.isNotEmpty() && allowedTopics.none { mqttTopicMatches(it, topic) }) {
                return Response.status(400).entity(
                    mapOf(
                        "error" to "MQTT topic is not allowed by broker credential",
                        "allowedTopics" to allowedTopics
                    )
                ).build()
            }
        }
        return null
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun sanitizeMqttConfig(configMap: Map<*, *>): Map<String, Any?> {
        val normalized = configMap.entries.associate { (k, v) ->
            (k?.toString() ?: "") to v
        }.toMutableMap()
        val credentialId = normalized["brokerCredentialId"]?.toString()?.trim()
        if (!credentialId.isNullOrBlank()) {
            normalized.remove("username")
            normalized.remove("password")
        }
        return normalized.filterKeys { it.isNotBlank() }
    }

    /**
     * Checks a connector as it would run: allowed settings, scope of the granted connection and
     * reachable destinations. Returns the refusal, or null.
     */
    private fun validateRuntime(connector: Connector, config: Any?, user: User): Response? {
        fun refuse(status: Int, message: String?) = Response.status(status).entity(mapOf("error" to message)).build()
        if (config !is Map<*, *>) return null
        @Suppress("UNCHECKED_CAST")
        val own = config as Map<String, Any?>
        val type = connector.connectorType ?: return null
        if (connector.connectionId == null) {
            if (requireConnection && type in ConnectionScope.TYPES && !user.isSuperAdmin()) {
                return refuse(403, "Connectors of type $type need a connection granted by a system administrator")
            }
            return destinations.error(type, connector.direction, own)?.let { refuse(400, it) }
        }
        val foreign = own.filterValues { it != null && it.toString().isNotBlank() }.keys - ConnectionScope.tenantFields(type)
        if (foreign.isNotEmpty()) return refuse(400, "Set by the connection, not by the connector: ${foreign.sorted().joinToString()}")
        return try {
            destinations.error(type, connector.direction, connections.effective(connector, own))?.let { refuse(400, it) }
        } catch (e: ConnectionUnavailableException) {
            refuse(400, e.message)
        }
    }

    /** `connectionId` of a request; empty or null means none. */
    private fun requestedConnection(request: Map<String, Any?>): UUID? = request["connectionId"]?.toString()?.ifBlank { null }?.let {
        parseUuid(it) ?: throw WebApplicationException(Response.status(400).entity(mapOf("error" to "Invalid connectionId")).build())
    }

    /**
     * Implements `extractBrokerCredentialId` for this source unit.
     */
    private fun extractBrokerCredentialId(connector: Connector): UUID? {
        val configRaw = try {
            EncryptionUtils.decrypt(connector.config ?: "{}")
        } catch (_: Exception) {
            "{}"
        }
        val configMap = try {
            objectMapper.readValue(configRaw, Map::class.java) as? Map<*, *> ?: emptyMap<String, Any>()
        } catch (_: Exception) {
            emptyMap<String, Any>()
        }
        val configuredId = configMap["brokerCredentialId"]?.toString()?.trim()
        return configuredId?.let { parseUuid(it) }
    }

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun connectorUsesBrokerCredential(connector: Connector, credentialId: UUID): Boolean {
        return extractBrokerCredentialId(connector) == credentialId
    }

    /**
     * Implements `brokerCredentialReferenceCounts` for this source unit.
     */
    private fun brokerCredentialReferenceCounts(tenantUuid: UUID): Map<UUID, Int> {
        val mqttConnectors = em.createQuery(
            "SELECT c FROM Connector c WHERE c.tenant.id = :tenantId AND c.connectorType = :connectorType",
            Connector::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .setParameter("connectorType", ConnectorType.MQTT)
            .resultList

        val counts = mutableMapOf<UUID, Int>()
        mqttConnectors.forEach { connector ->
            val credentialId = extractBrokerCredentialId(connector) ?: return@forEach
            counts[credentialId] = (counts[credentialId] ?: 0) + 1
        }
        return counts
    }

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun connectorReferenceCounts(tenantUuid: UUID): Map<UUID, Int> {
        val pipelines = em.createQuery(
            "SELECT p FROM Pipeline p WHERE p.tenant.id = :tenantId",
            Pipeline::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .resultList

        val counts = mutableMapOf<UUID, Int>()
        pipelines.forEach { pipeline ->
            val graphDefinition = pipeline.graphDefinition ?: return@forEach
            val graphMap = try {
                objectMapper.readValue(graphDefinition, Map::class.java) as? Map<*, *> ?: emptyMap<String, Any>()
            } catch (_: Exception) {
                emptyMap<String, Any>()
            }
            val nodes = graphMap["nodes"] as? List<*> ?: emptyList<Any>()
            nodes.forEach { node ->
                val nodeMap = node as? Map<*, *> ?: return@forEach
                val connectorId = nodeMap["connectorId"]?.toString()?.trim()?.let { parseUuid(it) } ?: return@forEach
                counts[connectorId] = (counts[connectorId] ?: 0) + 1
            }
        }
        return counts
    }

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun connectorReferenceSummaries(tenantUuid: UUID, connectorId: UUID): List<Map<String, Any?>> {
        val pipelines = em.createQuery(
            "SELECT p FROM Pipeline p WHERE p.tenant.id = :tenantId",
            Pipeline::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .resultList

        val references = mutableListOf<Map<String, Any?>>()
        pipelines.forEach { pipeline ->
            val graphDefinition = pipeline.graphDefinition ?: return@forEach
            val graphMap = try {
                objectMapper.readValue(graphDefinition, Map::class.java) as? Map<*, *> ?: emptyMap<String, Any>()
            } catch (_: Exception) {
                emptyMap<String, Any>()
            }
            val nodes = graphMap["nodes"] as? List<*> ?: emptyList<Any>()
            nodes.forEach { node ->
                val nodeMap = node as? Map<*, *> ?: return@forEach
                val nodeConnectorId = nodeMap["connectorId"]?.toString()?.trim()?.let { parseUuid(it) } ?: return@forEach
                if (nodeConnectorId != connectorId) return@forEach
                references.add(
                    mapOf(
                        "pipelineId" to pipeline.id,
                        "pipelineName" to pipeline.name,
                        "pipelineIsActive" to pipeline.isActive,
                        "nodeId" to nodeMap["id"],
                        "nodeType" to nodeMap["type"]
                    )
                )
            }
        }
        return references
    }

    /**
     * Implements `brokerCredentialToMap` for this source unit.
     */
    private fun brokerCredentialToMap(credential: BrokerCredential): Map<String, Any?> {
        val topics = try {
            objectMapper.readValue(credential.allowedTopics, List::class.java)
        } catch (_: Exception) {
            emptyList<String>()
        }
        return mapOf(
            "id" to credential.id,
            "tenantId" to credential.tenant?.id,
            "name" to credential.name,
            "username" to credential.username,
            "allowedTopics" to topics,
            "isActive" to credential.isActive,
            "createdAt" to credential.createdAt?.toString(),
            "updatedAt" to credential.updatedAt?.toString()
        )
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun normalizeTopics(raw: Any?): List<String> {
        return when (raw) {
            is List<*> -> raw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotBlank() }.distinct()
            is String -> raw.split(",", "\n").map { it.trim() }.filter { it.isNotBlank() }.distinct()
            else -> emptyList()
        }
    }

    /**
     * Implements `generateCredentialPassword` for this source unit.
     */
    private fun generateCredentialPassword(length: Int = 24): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@$%&*"
        val random = java.security.SecureRandom()
        return (1..length)
            .map { alphabet[random.nextInt(alphabet.length)] }
            .joinToString("")
    }
    
    @GET
    @Path("/mqtt/defaults")
    /**
     * Implements `mqttDefaults` for this source unit.
     */
    fun mqttDefaults(): Response {
        val currentUser = getCurrentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        if (!currentUser.hasAbilityAnywhere("connector:read")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        return Response.ok(
            mapOf(
                "internalBrokerUrl" to mqttInternalBrokerUrl,
                "externalBrokerUrl" to mqttExternalBrokerUrl,
                "websocketUrl" to mqttWebsocketUrl,
                "tenantTopicPrefix" to mqttTenantTopicPrefix,
                "integratedBrokerLabel" to "Integrated Mosquitto"
            )
        ).build()
    }

    @GET
    @Path("/mqtt/credentials")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun listMqttCredentials(@QueryParam("tenantId") tenantId: String?): Response {
        val tid = tenantId ?: getTenantIdFromToken()
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = parseUuid(tid)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()
        val currentUser = getCurrentUser()
        if (!canReadBrokerCredentials(currentUser, tid)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val credentials = em.createQuery(
            "SELECT b FROM BrokerCredential b WHERE b.tenant.id = :tenantId ORDER BY b.createdAt DESC",
            BrokerCredential::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .resultList
        val referenceCounts = brokerCredentialReferenceCounts(tenantUuid)

        return Response.ok(credentials.map { credential ->
            val credentialId = credential.id
            brokerCredentialToMap(credential) + mapOf(
                "referenceCount" to (if (credentialId != null) (referenceCounts[credentialId] ?: 0) else 0)
            )
        }).build()
    }

    @POST
    @Path("/mqtt/credentials")
    @Transactional
    /**
     * Creates or persists the requested state.
     */
    fun createMqttCredential(@QueryParam("tenantId") tenantId: String?, request: Map<String, Any>): Response {
        val tid = tenantId ?: (request["tenantId"] as? String) ?: getTenantIdFromToken()
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = parseUuid(tid)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()
        val currentUser = getCurrentUser()
        if (!canManageBrokerCredentials(currentUser, tid)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val tenant = em.find(Tenant::class.java, tenantUuid)
            ?: return Response.status(400).entity(mapOf("error" to "Tenant not found")).build()

        val name = (request["name"] as? String)?.trim()
            ?: return Response.status(400).entity(mapOf("error" to "Name is required")).build()
        if (name.isBlank()) {
            return Response.status(400).entity(mapOf("error" to "Name is required")).build()
        }
        val username = ((request["username"] as? String)?.trim()).takeUnless { it.isNullOrBlank() }
            ?: "mqtt_${name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')}_${UUID.randomUUID().toString().take(6)}"
        val password = ((request["password"] as? String)?.trim()).takeUnless { it.isNullOrBlank() }
            ?: generateCredentialPassword()
        val allowedTopics = normalizeTopics(request["allowedTopics"]).ifEmpty {
            listOf((request["defaultTopic"] as? String)?.trim()).filterNotNull().filter { it.isNotBlank() }
        }
        if (allowedTopics.isEmpty()) {
            return Response.status(400).entity(mapOf("error" to "allowedTopics must include at least one topic")).build()
        }
        topicProblem(allowedTopics, emptyList(), tid, currentUser)?.let { return it }

        val exists = em.createQuery(
            "SELECT COUNT(b) FROM BrokerCredential b WHERE (b.tenant.id = :tenantId AND b.name = :name) OR b.username = :username",
            java.lang.Long::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .setParameter("name", name)
            .setParameter("username", username)
            .singleResult
        if (exists > 0L || brokerUsers.isReserved(username)) {
            return Response.status(409).entity(mapOf("error" to "Credential name or username already exists")).build()
        }

        val credential = BrokerCredential().apply {
            this.tenant = tenant
            this.name = name
            this.username = username
            this.passwordEncrypted = EncryptionUtils.encrypt(password)
            this.allowedTopics = objectMapper.writeValueAsString(allowedTopics)
            this.isActive = request["isActive"] as? Boolean ?: true
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        credential.persist()
        brokerUsers.onChanged()
        audit.record(
            currentUser?.id,
            tenantUuid,
            "connector.mqtt_credential.created",
            "broker_credential",
            credential.id.toString(),
            mapOf("outcome" to "succeeded")
        )

        return Response.status(201).entity(
            brokerCredentialToMap(credential) + mapOf("password" to password)
        ).build()
    }

    @PATCH
    @Path("/mqtt/credentials/{id}")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun updateMqttCredential(@PathParam("id") id: String, request: Map<String, Any>): Response {
        val credentialId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid credential id")).build()
        val credential = em.find(BrokerCredential::class.java, credentialId)
            ?: return Response.status(404).entity(mapOf("error" to "Credential not found")).build()
        val tenantId = credential.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Credential tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canManageBrokerCredentials(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        (request["name"] as? String)?.trim()?.takeIf { it.isNotBlank() }?.let { credential.name = it }
        request["allowedTopics"]?.let {
            val topics = normalizeTopics(it)
            if (topics.isNotEmpty()) {
                val assigned = objectMapper.readValue(credential.allowedTopics, List::class.java).map { topic -> topic.toString() }
                topicProblem(topics, assigned, tenantId, currentUser)?.let { response -> return rollback(response) }
                credential.allowedTopics = objectMapper.writeValueAsString(topics)
            }
        }
        (request["isActive"] as? Boolean)?.let { credential.isActive = it }
        credential.updatedAt = java.time.Instant.now()
        credential.persist()
        brokerUsers.onChanged()
        audit.record(
            currentUser?.id,
            credential.tenant?.id,
            "connector.mqtt_credential.updated",
            "broker_credential",
            credential.id.toString(),
            mapOf("outcome" to "succeeded")
        )

        return Response.ok(brokerCredentialToMap(credential)).build()
    }

    @POST
    @Path("/mqtt/credentials/{id}/rotate-password")
    @Consumes(MediaType.WILDCARD)
    @Transactional
    /**
     * Implements `rotateMqttCredentialPassword` for this source unit.
     */
    fun rotateMqttCredentialPassword(@PathParam("id") id: String, request: Map<String, Any>?): Response {
        val credentialId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid credential id")).build()
        val credential = em.find(BrokerCredential::class.java, credentialId)
            ?: return Response.status(404).entity(mapOf("error" to "Credential not found")).build()
        val tenantId = credential.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Credential tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canManageBrokerCredentials(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val password = (request?.get("password") as? String)?.trim().takeUnless { it.isNullOrBlank() }
            ?: generateCredentialPassword()
        credential.passwordEncrypted = EncryptionUtils.encrypt(password)
        credential.updatedAt = java.time.Instant.now()
        credential.persist()
        brokerUsers.onChanged()
        audit.record(
            currentUser?.id,
            credential.tenant?.id,
            "connector.mqtt_credential.rotated",
            "broker_credential",
            credential.id.toString(),
            mapOf("outcome" to "succeeded")
        )

        return Response.ok(brokerCredentialToMap(credential) + mapOf("password" to password)).build()
    }

    @DELETE
    @Path("/mqtt/credentials/{id}")
    @Transactional
    /**
     * Removes, stops, or releases the requested state.
     */
    fun deleteMqttCredential(@PathParam("id") id: String): Response {
        val credentialId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid credential id")).build()
        val credential = em.find(BrokerCredential::class.java, credentialId)
            ?: return Response.status(404).entity(mapOf("error" to "Credential not found")).build()
        val tenantId = credential.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Credential tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canManageBrokerCredentials(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val tenantUuid = credential.tenant?.id
            ?: return Response.status(400).entity(mapOf("error" to "Credential tenant not found")).build()
        val mqttConnectors = em.createQuery(
            "SELECT c FROM Connector c WHERE c.tenant.id = :tenantId AND c.connectorType = :connectorType",
            Connector::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .setParameter("connectorType", ConnectorType.MQTT)
            .resultList

        val referencing = mqttConnectors.filter { connectorUsesBrokerCredential(it, credentialId) }
        if (referencing.isNotEmpty()) {
            return Response.status(409).entity(
                mapOf(
                    "error" to "Broker credential is in use by MQTT connectors",
                    "references" to referencing.take(20).map {
                        mapOf("id" to it.id, "name" to it.name)
                    },
                    "referenceCount" to referencing.size
                )
            ).build()
        }

        credential.delete()
        brokerUsers.onChanged()
        audit.record(
            currentUser?.id,
            tenantUuid,
            "connector.mqtt_credential.deleted",
            "broker_credential",
            credentialId.toString(),
            mapOf("outcome" to "succeeded")
        )
        return Response.noContent().build()
    }

    @GET
    /**
     * Retrieves or enumerates the requested state.
     */
    fun list(
        @QueryParam("tenantId") tenantId: String?,
        @QueryParam("type") type: String?,
        @QueryParam("direction") direction: String?,
        @QueryParam("q") query: String?,
        @QueryParam("isActive") isActive: Boolean?
    ): Response {
        val tid = tenantId ?: getTenantIdFromToken() ?: return Response.status(400)
            .entity(mapOf("error" to "tenantId is required"))
            .build()
        val tenantUuid = parseUuid(tid)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()

        val currentUser = getCurrentUser()
        if (currentUser == null || !SecurityUtils.canAccessTenant(currentUser, tid)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tid, "connector:read")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }
        
        if (em.find(Tenant::class.java, tenantUuid) == null) {
            return Response.status(400).entity(mapOf("error" to "Tenant not found")).build()
        }

        val parsedType = type?.let { parseConnectorType(it) }
        if (type != null && parsedType == null) {
            return Response.status(400).entity(mapOf("error" to "Invalid connector type")).build()
        }
        val parsedDirection = direction?.let { parseDirection(it) }
        if (direction != null && parsedDirection == null) {
            return Response.status(400).entity(mapOf("error" to "Invalid direction")).build()
        }

        val normalizedQuery = query?.trim()?.lowercase()
        val jpql = StringBuilder("SELECT c FROM Connector c WHERE c.tenant.id = :tenantId")
        if (parsedType != null) jpql.append(" AND c.connectorType = :type")
        if (parsedDirection != null) jpql.append(" AND c.direction = :direction")
        if (isActive != null) jpql.append(" AND c.isActive = :isActive")
        if (!normalizedQuery.isNullOrBlank()) {
            jpql.append(" AND (LOWER(c.name) LIKE :q OR LOWER(COALESCE(c.description, '')) LIKE :q)")
        }
        jpql.append(" ORDER BY c.createdAt DESC")

        val connectorQuery = em.createQuery(jpql.toString(), Connector::class.java)
            .setParameter("tenantId", tenantUuid)
        if (parsedType != null) connectorQuery.setParameter("type", parsedType)
        if (parsedDirection != null) connectorQuery.setParameter("direction", parsedDirection)
        if (isActive != null) connectorQuery.setParameter("isActive", isActive)
        if (!normalizedQuery.isNullOrBlank()) connectorQuery.setParameter("q", "%$normalizedQuery%")

        val connectors = connectorQuery.resultList
        
        val referenceCounts = connectorReferenceCounts(tenantUuid)
        return Response.ok(connectors.map { connector ->
            val connectorId = connector.id
            connectorToMap(
                connector,
                if (connectorId != null) (referenceCounts[connectorId] ?: 0) else 0
            )
        }).build()
    }
    
    @POST
    @Transactional
    /**
     * Creates or persists the requested state.
     */
    fun create(@QueryParam("tenantId") tenantIdQuery: String?, request: Map<String, Any>): Response {
        val tenantId = tenantIdQuery ?: (request["tenantId"] as? String) ?: getTenantIdFromToken()
        val name = request["name"] as? String ?: return Response.status(400)
            .entity(mapOf("error" to "Name is required"))
            .build()
        val connectorType = request["connectorType"] as? String ?: return Response.status(400)
            .entity(mapOf("error" to "Connector type is required"))
            .build()
        val direction = request["direction"] as? String ?: return Response.status(400)
            .entity(mapOf("error" to "Direction is required"))
            .build()

        val parsedConnectorType = parseConnectorType(connectorType)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector type")).build()
        if (direction.uppercase() == "BOTH") {
            return Response.status(400).entity(mapOf("error" to "Direction BOTH is no longer supported. Connectors must be INPUT or OUTPUT.")).build()
        }
        val parsedDirection = parseDirection(direction)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid direction. Must be INPUT or OUTPUT")).build()

        if (tenantId == null) {
            return Response.status(400)
                .entity(mapOf("error" to "Tenant ID is required"))
                .build()
        }

        val tenantUuid = parseUuid(tenantId)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()

        val tenant = em.find(Tenant::class.java, tenantUuid)
            ?: return Response.status(400).entity(mapOf("error" to "Tenant not found")).build()
        
        val configValue = request["config"] ?: emptyMap<String, Any>()
        val storedConfigValue: Any = if (parsedConnectorType == ConnectorType.MQTT && configValue is Map<*, *>) {
            val sanitized = sanitizeMqttConfig(configValue)
            validateMqttCredentialBinding(tenantUuid, sanitized)?.let { return it }
            sanitized
        } else {
            configValue
        }
        validateConnectorConfig(storedConfigValue)?.let { error ->
            return Response.status(400).entity(mapOf("error" to error)).build()
        }
        val configPlainJson = try {
            objectMapper.writeValueAsString(storedConfigValue)
        } catch (_: Exception) {
            "{}"
        }

        val currentUser = getCurrentUser()
        if (currentUser == null || !SecurityUtils.canAccessTenant(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        if (!SecurityUtils.hasAbility(currentUser, tenantId, "connector:write")) {
            return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
        }

        // Push-based connectors must not poll — they receive data via their connection managers
        val pollingAllowed = parsedConnectorType !in PUSH_ONLY_TYPES
        val requestedPolling = request["pollingEnabled"] as? Boolean ?: false
        if (requestedPolling && !pollingAllowed) {
            return Response.status(400).entity(
                mapOf("error" to "Polling is not supported for $parsedConnectorType connectors — they are push-based")
            ).build()
        }

        val connector = Connector().apply {
            this.name = name
            this.tenant = tenant
            this.connectorType = parsedConnectorType
            this.direction = parsedDirection
            this.config = EncryptionUtils.encrypt(configPlainJson)
            this.description = request["description"] as? String
            this.isActive = true
            this.pollingEnabled = if (pollingAllowed) requestedPolling else false
            this.pollingIntervalSeconds = (request["pollingIntervalSeconds"] as? Number)?.toInt() ?: 60
            this.connectionId = requestedConnection(request)
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        validateRuntime(connector, storedConfigValue, currentUser)?.let { return it }
        connector.persist()
        recordRevision(connector, getCurrentUser()?.id)
        // The response is immediately followed by connector reads/activation in the SPA and
        // runtime managers; force the insert before publishing the identifier externally.
        em.flush()
        audit.record(
            currentUser.id,
            tenantUuid,
            "connector.created",
            "connector",
            connector.id.toString(),
            mapOf("outcome" to "succeeded", "connectorType" to parsedConnectorType.name, "direction" to parsedDirection.name, "connectionId" to connector.connectionId)
        )

        // Refresh connection managers once the transaction has committed
        val createdId = connector.id
        if (createdId != null) {
            val refreshMqtt = mqttConnectionManager
            val refreshWebSocket = webSocketConnectionManager
            val refreshPolling = connectorPollingService
            afterCommit.run {
                when (parsedConnectorType) {
                    ConnectorType.MQTT -> if (parsedDirection == Direction.INPUT) refreshMqtt.refreshConnector(createdId)
                    ConnectorType.WEBSOCKET -> if (parsedDirection == Direction.INPUT) refreshWebSocket.refreshConnector(createdId)
                    else -> if (pollingAllowed && requestedPolling) refreshPolling.onConnectorChanged(createdId)
                }
            }
        }

        return Response.status(201).entity(mapOf(
            "id" to connector.id,
            "name" to connector.name,
            "connectorType" to connector.connectorType?.name,
            "direction" to connector.direction?.name
        )).build()
    }

    @GET
    @Path("/{id}")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun get(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
        val tenantId = getTenantIdFromToken()
        return if (connector != null) {
            val currentUser = getCurrentUser()
            if (tenantId != null && connector.tenant?.id?.toString() != tenantId) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (currentUser == null || !SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString())) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (!SecurityUtils.hasAbility(currentUser, connector.tenant?.id.toString(), "connector:read")) {
                return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
            }
            Response.ok(connectorToMap(connector)).build()
        } else {
            Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        }
    }

    @GET
    @Path("/{id}/references")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getReferences(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = connector.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canReadConnector(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val references = connector.tenant?.id?.let { connectorReferenceSummaries(it, connectorId) } ?: emptyList()
        return Response.ok(
            mapOf(
                "connectorId" to connector.id,
                "connectorName" to connector.name,
                "referenceCount" to references.size,
                "references" to references
            )
        ).build()
    }

    @GET
    @Path("/{id}/impact")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getImpact(
        @PathParam("id") id: String,
        @QueryParam("sinceHours") sinceHours: Int?,
        @QueryParam("activeOnly") activeOnly: Boolean?,
        @QueryParam("riskAtLeast") riskAtLeast: String?
    ): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = connector.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canReadConnector(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val hours = sinceHours ?: 24
        if (hours !in setOf(1, 24, 168)) {
            return Response.status(400).entity(mapOf("error" to "Invalid sinceHours")).build()
        }
        val riskThreshold = riskAtLeast?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
        if (riskThreshold != null && riskThreshold !in setOf("LOW", "MEDIUM", "HIGH")) {
            return Response.status(400).entity(mapOf("error" to "Invalid riskAtLeast")).build()
        }
        val riskRank = mapOf("LOW" to 1, "MEDIUM" to 2, "HIGH" to 3)
        val sinceInstant = java.time.Instant.now().minus(java.time.Duration.ofHours(hours.toLong()))

        val references = connector.tenant?.id?.let { connectorReferenceSummaries(it, connectorId) } ?: emptyList()
        val grouped = references.groupBy { it["pipelineId"]?.toString() ?: "" }.filterKeys { it.isNotBlank() }

        val impactedPipelines = grouped.entries.mapNotNull { entry ->
            val pipelineUuid = parseUuid(entry.key) ?: return@mapNotNull null
            val pipeline = em.find(Pipeline::class.java, pipelineUuid) ?: return@mapNotNull null
            if (activeOnly == true && !pipeline.isActive) return@mapNotNull null
            val latestRun = em.createQuery(
                "SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId ORDER BY r.startedAt DESC",
                PipelineRun::class.java
            )
                .setParameter("pipelineId", pipelineUuid)
                .setMaxResults(1)
                .resultList
                .firstOrNull()
            val latestFailedRun = em.createQuery(
                "SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId AND r.status = :failedStatus ORDER BY r.startedAt DESC",
                PipelineRun::class.java
            )
                .setParameter("pipelineId", pipelineUuid)
                .setParameter("failedStatus", com.dataturntable.pipeline.PipelineRunStatus.FAILED)
                .setMaxResults(1)
                .resultList
                .firstOrNull()
            val recentRuns = em.createQuery(
                "SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId AND r.startedAt >= :since ORDER BY r.startedAt DESC",
                PipelineRun::class.java
            )
                .setParameter("pipelineId", pipelineUuid)
                .setParameter("since", sinceInstant)
                .setMaxResults(200)
                .resultList
            val recentTotal = recentRuns.size
            val recentFailed = recentRuns.count { it.status.name == "FAILED" }
            val recentSuccess = recentRuns.count { it.status.name == "SUCCESS" }
            val recentInFlight = recentRuns.count { it.status.name == "RUNNING" || it.status.name == "PENDING" }
            val recentSuccessRate = if (recentTotal > 0) recentSuccess.toDouble() / recentTotal else 0.0
            var impactPriorityScore = 0
            if (pipeline.isActive) impactPriorityScore += 40
            if (recentFailed > 0) impactPriorityScore += 25
            if (latestRun?.status?.name == "FAILED") impactPriorityScore += 15
            if (recentInFlight > 0) impactPriorityScore += 10
            if (recentTotal > 0 && recentSuccessRate < 0.5) impactPriorityScore += 15
            impactPriorityScore += kotlin.math.min(20, entry.value.size * 5)
            val riskLevel = when {
                impactPriorityScore >= 70 -> "HIGH"
                impactPriorityScore >= 40 -> "MEDIUM"
                else -> "LOW"
            }

            mapOf(
                "pipelineId" to pipeline.id,
                "pipelineName" to pipeline.name,
                "pipelineIsActive" to pipeline.isActive,
                "nodeReferenceCount" to entry.value.size,
                "nodeReferences" to entry.value.map {
                    mapOf(
                        "nodeId" to it["nodeId"],
                        "nodeType" to it["nodeType"]
                    )
                },
                "latestRunId" to latestRun?.id,
                "latestRunStatus" to latestRun?.status?.name,
                "latestRunStartedAt" to latestRun?.startedAt,
                "latestFailedRunId" to latestFailedRun?.id,
                "latestFailedRunStartedAt" to latestFailedRun?.startedAt,
                "latestFailedRunErrorMessage" to latestFailedRun?.errorMessage,
                "windowSinceHours" to hours,
                "recentRuns" to recentTotal,
                "recentFailedRuns" to recentFailed,
                "recentInFlightRuns" to recentInFlight,
                "recentSuccessRate" to recentSuccessRate,
                "impactPriorityScore" to impactPriorityScore,
                "riskLevel" to riskLevel
            )
        }.filter { pipelineImpact ->
            if (riskThreshold == null) return@filter true
            val level = (pipelineImpact["riskLevel"]?.toString() ?: "LOW").uppercase()
            (riskRank[level] ?: 1) >= (riskRank[riskThreshold] ?: 1)
        }.sortedWith(
            compareByDescending<Map<String, Any?>> { (it["impactPriorityScore"] as? Int) ?: 0 }
                .thenBy { (it["pipelineName"] ?: "").toString() }
        )
        val highRiskCount = impactedPipelines.count { (it["riskLevel"]?.toString() ?: "LOW") == "HIGH" }
        val mediumRiskCount = impactedPipelines.count { (it["riskLevel"]?.toString() ?: "LOW") == "MEDIUM" }
        val lowRiskCount = impactedPipelines.count { (it["riskLevel"]?.toString() ?: "LOW") == "LOW" }
        val activeImpactedPipelineCount = impactedPipelines.count { (it["pipelineIsActive"] as? Boolean) == true }

        return Response.ok(
            mapOf(
                "connectorId" to connector.id,
                "connectorName" to connector.name,
                "sinceHours" to hours,
                "activeOnly" to (activeOnly == true),
                "riskAtLeast" to riskThreshold,
                "referenceCount" to references.size,
                "impactedPipelineCount" to impactedPipelines.size,
                "activeImpactedPipelineCount" to activeImpactedPipelineCount,
                "highRiskCount" to highRiskCount,
                "mediumRiskCount" to mediumRiskCount,
                "lowRiskCount" to lowRiskCount,
                "impactedPipelines" to impactedPipelines
            )
        ).build()
    }

    @POST
    @Path("/{id}/clone")
    @Consumes(MediaType.WILDCARD)
    @Transactional
    /**
     * Implements `cloneConnector` for this source unit.
     */
    fun cloneConnector(@PathParam("id") id: String, request: Map<String, Any>?): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val source = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = source.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canWriteConnector(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        if (requireConnection && source.connectionId == null && source.connectorType in ConnectionScope.TYPES && currentUser?.isSuperAdmin() != true) {
            return Response.status(403).entity(mapOf("error" to "Connectors of type ${source.connectorType} need a connection granted by a system administrator")).build()
        }
        val requestedName = request?.get("name")?.toString()?.trim()
        val cloneName = if (!requestedName.isNullOrBlank()) requestedName else "${source.name} Copy"
        val keepSecrets = request?.get("keepSecrets") as? Boolean ?: false
        val requestedDirection = request?.get("direction")?.toString()?.trim()
        val cloneDirection = if (!requestedDirection.isNullOrBlank()) {
            parseDirection(requestedDirection)
                ?: return Response.status(400).entity(mapOf("error" to "Invalid direction")).build()
        } else {
            source.direction
        }
        val cloneDescription = if (request?.containsKey("description") == true) {
            request["description"]?.toString()?.trim()?.ifBlank { null }
        } else {
            source.description
        }

        val decryptedSourceConfig = try {
            EncryptionUtils.decrypt(source.config ?: "{}")
        } catch (_: Exception) {
            "{}"
        }
        val parsedSourceConfig = try {
            objectMapper.readValue(decryptedSourceConfig, Any::class.java)
        } catch (_: Exception) {
            emptyMap<String, Any>()
        }
        val clonedConfig = if (keepSecrets) parsedSourceConfig else stripSensitiveConfig(parsedSourceConfig)
        val clonedConfigJson = try {
            objectMapper.writeValueAsString(clonedConfig)
        } catch (_: Exception) {
            "{}"
        }

        val clone = Connector().apply {
            this.name = cloneName
            this.tenant = source.tenant
            this.connectorType = source.connectorType
            this.direction = cloneDirection
            this.connectionId = source.connectionId
            this.config = EncryptionUtils.encrypt(clonedConfigJson)
            this.description = cloneDescription
            this.isActive = false
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        clone.persist()
        audit.record(currentUser?.id, clone.tenant?.id, "connector.cloned", "connector", clone.id.toString(),
            mapOf("outcome" to "succeeded", "name" to clone.name, "sourceConnectorId" to source.id, "secretsKept" to keepSecrets))

        return Response.status(201).entity(
            connectorToMap(clone, 0) + mapOf(
                "clonedFromConnectorId" to source.id,
                "secretsStripped" to !keepSecrets,
                "message" to if (keepSecrets) "Connector cloned in disconnected state" else "Connector cloned in disconnected state with sensitive config removed"
            )
        ).build()
    }

    @POST
    @Path("/{id}/connect")
    @Consumes(MediaType.WILDCARD)
    @Transactional
    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    fun connect(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = connector.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canWriteConnector(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        connector.isActive = true
        connector.updatedAt = java.time.Instant.now()
        connector.persist()

        val cId = connector.id
        if (cId != null) {
            val refreshMqtt = mqttConnectionManager
            val refreshWebSocket = webSocketConnectionManager
            val refreshPolling = connectorPollingService
            afterCommit.run {
                when (connector.connectorType) {
                    ConnectorType.MQTT -> if (connector.direction == Direction.INPUT) refreshMqtt.refreshConnector(cId)
                    ConnectorType.WEBSOCKET -> if (connector.direction == Direction.INPUT) refreshWebSocket.refreshConnector(cId)
                    else -> refreshPolling.onConnectorChanged(cId)
                }
            }
        }

        audit.record(currentUser?.id, connector.tenant?.id, "connector.connected", "connector", connector.id.toString(), mapOf("outcome" to "succeeded", "name" to connector.name))
        return Response.ok(connectorToMap(connector) + mapOf("message" to "Connector connected")).build()
    }

    @POST
    @Path("/{id}/disconnect")
    @Consumes(MediaType.WILDCARD)
    @Transactional
    /**
     * Removes, stops, or releases the requested state.
     */
    fun disconnect(@PathParam("id") id: String, @QueryParam("force") force: Boolean?): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = connector.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canWriteConnector(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        if (connector.isActive && force != true) {
            val tenantUuid = connector.tenant?.id
                ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
            val references = connectorReferenceSummaries(tenantUuid, connectorId)
            val impactedPipelines = references
                .groupBy { it["pipelineId"]?.toString() ?: "" }
                .filterKeys { it.isNotBlank() }
                .mapNotNull { entry ->
                    val pipelineUuid = parseUuid(entry.key) ?: return@mapNotNull null
                    val pipeline = em.find(Pipeline::class.java, pipelineUuid) ?: return@mapNotNull null
                    if (!pipeline.isActive) return@mapNotNull null
                    mapOf(
                        "pipelineId" to pipeline.id,
                        "pipelineName" to pipeline.name,
                        "nodeReferenceCount" to entry.value.size
                    )
                }
            if (impactedPipelines.isNotEmpty()) {
                return Response.status(409).entity(
                    mapOf(
                        "error" to "Disconnect blocked: connector is used by active pipelines",
                        "requiresForce" to true,
                        "activeImpactedPipelineCount" to impactedPipelines.size,
                        "impactedPipelines" to impactedPipelines.take(20)
                    )
                ).build()
            }
        }

        connector.isActive = false
        connector.updatedAt = java.time.Instant.now()
        connector.persist()

        val cId = connector.id
        if (cId != null) {
            val refreshMqtt = mqttConnectionManager
            val refreshWebSocket = webSocketConnectionManager
            val refreshPolling = connectorPollingService
            afterCommit.run {
                when (connector.connectorType) {
                    ConnectorType.MQTT -> if (connector.direction == Direction.INPUT) refreshMqtt.disconnectConnector(cId)
                    ConnectorType.WEBSOCKET -> if (connector.direction == Direction.INPUT) refreshWebSocket.disconnectConnector(cId)
                    else -> refreshPolling.cancelConnector(cId)
                }
            }
        }

        audit.record(currentUser?.id, connector.tenant?.id, "connector.disconnected", "connector", connector.id.toString(), mapOf("outcome" to "succeeded", "name" to connector.name, "forced" to (force == true)))
        return Response.ok(connectorToMap(connector) + mapOf("message" to "Connector disconnected")).build()
    }

    @POST
    @Path("/{id}/test")
    @Consumes(MediaType.WILDCARD)
    /**
     * Implements `testConnection` for this source unit.
     */
    fun testConnection(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = connector.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
        val currentUser = getCurrentUser()
        if (!canReadConnector(currentUser, tenantId)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }

        val decrypted = EncryptionUtils.decrypt(connector.config ?: "{}")
        val configValue = try {
            objectMapper.readValue(decrypted, Map::class.java) as? Map<*, *> ?: emptyMap<String, Any>()
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Connector config is not valid JSON")).build()
        }

        val requiredKeys = when (connector.connectorType) {
            // MQTT: topics are configured per pipeline node (mqttTopic field), not per connector
            ConnectorType.MQTT -> listOf("broker")
            ConnectorType.REST -> listOf("baseUrl")
            ConnectorType.WEBSOCKET -> listOf("url")
            ConnectorType.UDP -> listOf("host", "port")
            ConnectorType.FILE -> listOf("path")
            ConnectorType.FTP -> listOf("host", "path")
            ConnectorType.SFTP -> listOf("host", "username", "path")
            ConnectorType.EMAIL -> listOf("host", "username")
            ConnectorType.S3, ConnectorType.ICEBERG, ConnectorType.JDBC -> LakehouseConfig.requiredFields(connector.connectorType!!)
            ConnectorType.CUSTOM -> emptyList()
            null -> emptyList()
        }
        @Suppress("UNCHECKED_CAST")
        val typedConfig = try {
            if (connector.connectionId == null) configValue as Map<String, Any?> else connections.effective(connector, configValue as Map<String, Any?>)
        } catch (e: ConnectionUnavailableException) {
            return Response.ok(mapOf("ok" to false, "message" to e.message, "connectorId" to connector.id, "connectorType" to connector.connectorType?.name,
                "direction" to connector.direction?.name, "isActive" to connector.isActive)).build()
        }
        val missing = requiredKeys.filter { key ->
            val value = typedConfig[key]
            value == null || (value is String && value.isBlank())
        }
        if (missing.isNotEmpty()) {
            return Response.status(400).entity(
                mapOf("error" to "Connector config missing required fields", "missing" to missing)
            ).build()
        }

        // Inboxes: log in and list what is waiting, without changing anything.
        if (connector.connectorType in INBOX_TYPES && connector.direction == Direction.INPUT) {
            val (ok, message) = try {
                inboxPoller.open(connector, connectorRuntime.resolveRuntimeConfig(connector)).use { source ->
                    val items = source.list()
                    true to "Connected — ${items.size} item${if (items.size == 1) "" else "s"} waiting" +
                        (items.firstOrNull()?.let { ", oldest: ${it.name}" } ?: "")
                }
            } catch (e: Exception) {
                false to (e.message ?: e.javaClass.simpleName)
            }
            return Response.ok(mapOf(
                "ok"            to ok,
                "message"       to message,
                "connectorId"   to connector.id,
                "connectorType" to connector.connectorType?.name,
                "direction"     to connector.direction?.name,
                "isActive"      to connector.isActive,
            )).build()
        }

        // Batched outputs: open the target without writing.
        if (connector.connectorType in BATCH_TYPES) {
            val (ok, message) = try {
                true to batchWriter.test(connector.connectorType!!, connectorRuntime.resolveRuntimeConfig(connector))
            } catch (e: Exception) {
                false to (e.message ?: e.javaClass.simpleName)
            }
            return Response.ok(mapOf(
                "ok"            to ok,
                "message"       to message,
                "connectorId"   to connector.id,
                "connectorType" to connector.connectorType?.name,
                "direction"     to connector.direction?.name,
                "isActive"      to connector.isActive,
            )).build()
        }

        // For MQTT connectors, perform a real broker connectivity check
        if (connector.connectorType == ConnectorType.MQTT) {
            val (ok, message) = mqttConnectionManager.testBrokerConnection(typedConfig)
            return Response.ok(mapOf(
                "ok"            to ok,
                "message"       to message,
                "connectorId"   to connector.id,
                "connectorType" to connector.connectorType?.name,
                "direction"     to connector.direction?.name,
                "isActive"      to connector.isActive,
            )).build()
        }

        return Response.ok(mapOf(
            "ok"            to true,
            "message"       to "Connector configuration validated",
            "connectorId"   to connector.id,
            "connectorType" to connector.connectorType?.name,
            "direction"     to connector.direction?.name,
            "isActive"      to connector.isActive,
        )).build()
    }

    // ── Batched output (S3, Iceberg, SQL) ─────────────────────────────────────

    /** Records the target refused, newest first, with the reason. */
    @GET
    @Path("/{id}/rejected")
    fun rejectedDeliveries(@PathParam("id") id: String, @QueryParam("limit") @DefaultValue("50") limit: Int): Response {
        val connector = parseUuid(id)?.let { em.find(Connector::class.java, it) }
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        if (!canReadConnector(getCurrentUser(), connector.tenant?.id.toString())) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        return Response.ok(batchWriter.failed(connector.id!!, limit.coerceIn(1, 500)).map {
            mapOf("id" to it.id, "records" to it.records, "error" to it.error, "createdAt" to it.createdAt)
        }).build()
    }

    /** Writes the refused records again after the cause was corrected. */
    @POST
    @Path("/{id}/rejected/retry")
    @Consumes(MediaType.WILDCARD)
    @Transactional
    fun retryRejected(@PathParam("id") id: String): Response = onRejected(id, "connector.rejected.retried") { batchWriter.retryFailed(it) }

    /** Gives up the refused records for good. */
    @DELETE
    @Path("/{id}/rejected")
    @Transactional
    fun discardRejected(@PathParam("id") id: String): Response = onRejected(id, "connector.rejected.discarded") { batchWriter.discardFailed(it) }

    private fun onRejected(id: String, action: String, change: (UUID) -> Int): Response {
        val connector = parseUuid(id)?.let { em.find(Connector::class.java, it) }
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        if (!canWriteConnector(getCurrentUser(), connector.tenant?.id.toString())) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val count = change(connector.id!!)
        audit.record(getCurrentUser()?.id, connector.tenant?.id, action, "connector", connector.id.toString(),
            mapOf("outcome" to "succeeded", "deliveries" to count))
        return Response.ok(mapOf("deliveries" to count)).build()
    }

    // ── Inbox ledger ──────────────────────────────────────────────────────────

    /** Items an inbox connector has read, newest first. */
    @GET
    @Path("/{id}/inbox")
    fun inboxItems(@PathParam("id") id: String, @QueryParam("limit") @DefaultValue("50") limit: Int): Response {
        val connector = parseUuid(id)?.let { em.find(Connector::class.java, it) }
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        if (!canReadConnector(getCurrentUser(), connector.tenant?.id.toString())) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        return Response.ok(inboxPoller.recent(connector.id!!, limit.coerceIn(1, 500)).map {
            mapOf("id" to it.id, "name" to it.name, "size" to it.size, "status" to it.status, "chunks" to it.chunks,
                "records" to it.records, "error" to it.error, "firstSeenAt" to it.firstSeenAt, "queuedAt" to it.queuedAt,
                "acknowledgedAt" to it.acknowledgedAt)
        }).build()
    }

    /** Reads a FAILED item again on the next poll, e.g. after the parse settings were fixed. */
    @POST
    @Path("/{id}/inbox/{itemId}/retry")
    @Consumes(MediaType.WILDCARD)
    fun retryInboxItem(@PathParam("id") id: String, @PathParam("itemId") itemId: String): Response {
        val connector = parseUuid(id)?.let { em.find(Connector::class.java, it) }
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        if (!canWriteConnector(getCurrentUser(), connector.tenant?.id.toString())) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val item = parseUuid(itemId) ?: return Response.status(400).entity(mapOf("error" to "Invalid item id")).build()
        return if (inboxPoller.retry(connector.id!!, item)) {
            audit.record(getCurrentUser()?.id, connector.tenant?.id, "connector.inbox.retried", "connector", connector.id.toString(), mapOf("outcome" to "succeeded", "itemId" to item))
            Response.noContent().build()
        } else Response.status(409).entity(mapOf("error" to "Only failed items can be retried")).build()
    }

    // ── Status endpoints ──────────────────────────────────────────────────────

    /**
     * GET /connectors/{id}/status
     * Returns runtime health checks for a single connector.
     */
    @GET
    @Path("/{id}/status")
    fun getStatus(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val tenantId = getTenantIdFromToken()
        if (tenantId != null && connector.tenant?.id?.toString() != tenantId) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val currentUser = getCurrentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString())) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        return Response.ok(connectorStatusService.getStatus(connector)).build()
    }

    /**
     * GET /connectors/{id}/lease
     *
     * Exposes persistent-connector HA ownership so operators can answer "which runtime
     * instance currently owns this connector" during failover diagnosis — the lease/fencing
     * mechanism in ConnectorLeaseService was previously invisible to any API.
     */
    @GET
    @Path("/{id}/lease")
    fun getLease(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val currentUser = getCurrentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString()) || !SecurityUtils.hasAbility(currentUser, connector.tenant?.id.toString(), "connector:read")) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val lease = em.find(ConnectorRuntimeLease::class.java, connectorId)
        if (lease == null) {
            return Response.ok(mapOf(
                "connectorId" to connectorId,
                "owned" to false,
                "ownerInstanceId" to null,
                "runtimeRole" to null,
                "fencingToken" to null,
                "leaseUntil" to null
            )).build()
        }
        val leaseActive = lease.leaseUntil.isAfter(java.time.Instant.now())
        return Response.ok(mapOf(
            "connectorId" to connectorId,
            "owned" to leaseActive,
            "ownerInstanceId" to lease.ownerInstanceId,
            "runtimeRole" to lease.runtimeRole,
            "fencingToken" to lease.fencingToken,
            "leaseUntil" to lease.leaseUntil,
            "updatedAt" to lease.updatedAt
        )).build()
    }

    @GET
    @Path("/{id}/revisions")
    fun listRevisions(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val currentUser = getCurrentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString()) || !SecurityUtils.hasAbility(currentUser, connector.tenant?.id.toString(), "connector:read")) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val revisions = em.createQuery(
            "SELECT r FROM ConnectorRevision r WHERE r.connectorId = :connectorId ORDER BY r.revision DESC",
            ConnectorRevision::class.java
        ).setParameter("connectorId", connectorId).resultList
        return Response.ok(revisions.map { revision ->
            mapOf(
                "id" to revision.id,
                "revision" to revision.revision,
                "createdBy" to revision.createdBy,
                "createdAt" to revision.createdAt
            )
        }).build()
    }

    @POST
    @Path("/{id}/revisions/{revision}/restore")
    @Transactional
    fun restoreRevision(@PathParam("id") id: String, @PathParam("revision") revision: Int): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        if (revision < 1) return Response.status(400).entity(mapOf("error" to "Invalid revision")).build()
        val connector = em.find(Connector::class.java, connectorId)
            ?: return Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        val currentUser = getCurrentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString()) || !SecurityUtils.hasAbility(currentUser, connector.tenant?.id.toString(), "connector:write")) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val stored = em.createQuery(
            "SELECT r FROM ConnectorRevision r WHERE r.connectorId = :connectorId AND r.revision = :revision",
            ConnectorRevision::class.java
        ).setParameter("connectorId", connectorId).setParameter("revision", revision).resultList.firstOrNull()
            ?: return Response.status(404).entity(mapOf("error" to "Connector revision not found")).build()
        @Suppress("UNCHECKED_CAST")
        val snapshot = objectMapper.readValue(stored.snapshot, Map::class.java) as Map<String, Any?>
        connector.name = snapshot["name"] as? String ?: connector.name
        connector.connectorType = (snapshot["connectorType"] as? String)?.let(::parseConnectorType) ?: connector.connectorType
        connector.direction = (snapshot["direction"] as? String)?.let(::parseDirection) ?: connector.direction
        connector.config = snapshot["configEncrypted"] as? String ?: connector.config
        connector.connectionId = snapshot["connectionId"]?.toString()?.let(::parseUuid)?.takeIf { em.find(ExternalConnection::class.java, it) != null }
        validateRuntime(connector, objectMapper.readValue(EncryptionUtils.decrypt(connector.config), Map::class.java), currentUser)?.let { return rollback(it) }
        connector.description = snapshot["description"] as? String
        connector.isActive = snapshot["isActive"] as? Boolean ?: connector.isActive
        connector.pollingEnabled = snapshot["pollingEnabled"] as? Boolean ?: connector.pollingEnabled
        connector.pollingIntervalSeconds = (snapshot["pollingIntervalSeconds"] as? Number)?.toInt() ?: connector.pollingIntervalSeconds
        connector.updatedAt = java.time.Instant.now()
        recordRevision(connector, currentUser.id)
        val updatedId = connector.id!!
        when (connector.connectorType) {
            ConnectorType.MQTT -> mqttConnectionManager.refreshConnector(updatedId)
            ConnectorType.WEBSOCKET -> webSocketConnectionManager.refreshConnector(updatedId)
            else -> connectorPollingService.onConnectorChanged(updatedId)
        }
        audit.record(currentUser.id, connector.tenant?.id, "connector.revision.restored", "connector", connector.id.toString(), mapOf("outcome" to "succeeded", "name" to connector.name, "revision" to revision))
        return Response.ok(mapOf("id" to connector.id, "restoredFromRevision" to revision)).build()
    }

    /**
     * GET /connectors/statuses?tenantId=...
     * Returns a map of connectorId → ConnectorStatusDto for all connectors in the tenant.
     * Note: literal path "statuses" takes priority over the {id} path parameter in JAX-RS routing.
     */
    @GET
    @Path("/statuses")
    fun getStatuses(@QueryParam("tenantId") tenantId: String?): Response {
        val tid = tenantId ?: getTenantIdFromToken()
            ?: return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        val tenantUuid = parseUuid(tid)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid tenantId")).build()
        val currentUser = getCurrentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        if (!SecurityUtils.canAccessTenant(currentUser, tid)) {
            return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
        }
        val connectors = em.createQuery(
            "SELECT c FROM Connector c WHERE c.tenant.id = :tenantId",
            Connector::class.java
        ).setParameter("tenantId", tenantUuid).resultList

        val statuses = connectors.associate { connector ->
            connector.id!!.toString() to connectorStatusService.getStatus(connector)
        }
        return Response.ok(statuses).build()
    }

    @PATCH
    @Path("/{id}")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun update(@PathParam("id") id: String, request: Map<String, Any>): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
        val tenantId = getTenantIdFromToken()
        return if (connector != null) {
            val currentUser = getCurrentUser()
            if (tenantId != null && connector.tenant?.id?.toString() != tenantId) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (currentUser == null || !SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString())) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (!SecurityUtils.hasAbility(currentUser, connector.tenant?.id.toString(), "connector:write")) {
                return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
            }
            request["name"]?.let { connector.name = it as String }
            request["connectorType"]?.let {
                val parsed = parseConnectorType(it as String)
                    ?: return Response.status(400).entity(mapOf("error" to "Invalid connector type")).build()
                connector.connectorType = parsed
            }
            request["direction"]?.let {
                val dirStr = (it as String).uppercase()
                if (dirStr == "BOTH") {
                    return Response.status(400).entity(mapOf("error" to "Direction BOTH is no longer supported. Use INPUT or OUTPUT.")).build()
                }
                val parsed = parseDirection(dirStr)
                    ?: return Response.status(400).entity(mapOf("error" to "Invalid direction. Must be INPUT or OUTPUT")).build()
                connector.direction = parsed
            }
            (request["pollingEnabled"] as? Boolean)?.let { requested ->
                if (requested && connector.connectorType in PUSH_ONLY_TYPES) {
                    return Response.status(400).entity(
                        mapOf("error" to "Polling is not supported for ${connector.connectorType} connectors")
                    ).build()
                }
                connector.pollingEnabled = requested
            }
            (request["pollingIntervalSeconds"] as? Number)?.let { connector.pollingIntervalSeconds = it.toInt() }
            request["config"]?.let {
                if (it is Map<*, *> && it.isEmpty()) {
                    return@let
                }
                // Decrypt existing config so we can restore any "********" sentinel values
                // that the GET response masked — we must never store "********" as the real secret.
                @Suppress("UNCHECKED_CAST")
                val existingConfig: Map<String, Any?> = try {
                    val dec = EncryptionUtils.decrypt(connector.config ?: "{}")
                    objectMapper.readValue(dec, Map::class.java) as Map<String, Any?>
                } catch (_: Exception) { emptyMap() }

                val effectiveConfigValue: Any = if (connector.connectorType == ConnectorType.MQTT && it is Map<*, *>) {
                    val tenantUuid = connector.tenant?.id
                        ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
                    val sanitized = sanitizeMqttConfig(it)
                    validateMqttCredentialBinding(tenantUuid, sanitized)?.let { response -> return response }
                    restoreMaskedFields(sanitized, existingConfig)
                } else if (it is Map<*, *>) {
                    restoreMaskedFields(it, existingConfig)
                } else {
                    it
                }
                validateConnectorConfig(effectiveConfigValue)?.let { error ->
                    return Response.status(400).entity(mapOf("error" to error)).build()
                }
                val plain = try { objectMapper.writeValueAsString(effectiveConfigValue) } catch (_: Exception) { effectiveConfigValue.toString() }
                connector.config = EncryptionUtils.encrypt(plain)
            }
            if (request.keys.any { it in setOf("config", "connectionId", "connectorType", "direction") }) {
                if ("connectionId" in request) connector.connectionId = requestedConnection(request)
                val own = objectMapper.readValue(EncryptionUtils.decrypt(connector.config), Map::class.java)
                validateRuntime(connector, own, currentUser)?.let { return rollback(it) }
            }
            request["description"]?.let { connector.description = it as String }
            request["isActive"]?.let { connector.isActive = it as Boolean }
            connector.updatedAt = java.time.Instant.now()
            connector.persist()
            recordRevision(connector, currentUser.id)
            audit.record(
                currentUser.id,
                connector.tenant?.id,
                "connector.updated",
                "connector",
                connector.id.toString(),
                mapOf("outcome" to "succeeded")
            )

            // Refresh connection managers
            val updatedId = connector.id
            if (updatedId != null) {
                val refreshMqtt = mqttConnectionManager
                val refreshWebSocket = webSocketConnectionManager
                val refreshPolling = connectorPollingService
                afterCommit.run {
                    when (connector.connectorType) {
                        ConnectorType.MQTT -> refreshMqtt.refreshConnector(updatedId)
                        ConnectorType.WEBSOCKET -> refreshWebSocket.refreshConnector(updatedId)
                        else -> refreshPolling.onConnectorChanged(updatedId)
                    }
                }
            }

            Response.ok(mapOf(
                "id" to connector.id,
                "name" to connector.name,
                "connectorType" to connector.connectorType?.name,
                "direction" to connector.direction?.name,
                "isActive" to connector.isActive
            )).build()
        } else {
            Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        }
    }

    private fun recordRevision(connector: Connector, userId: UUID?) {
        val connectorId = connector.id ?: return
        val nextRevision = (em.createQuery(
            "SELECT COALESCE(MAX(r.revision), 0) FROM ConnectorRevision r WHERE r.connectorId = :connectorId",
            java.lang.Integer::class.java
        ).setParameter("connectorId", connectorId).singleResult?.toInt() ?: 0) + 1
        val snapshot = objectMapper.writeValueAsString(mapOf(
            "name" to connector.name,
            "connectorType" to connector.connectorType?.name,
            "direction" to connector.direction?.name,
            "configEncrypted" to connector.config,
            "connectionId" to connector.connectionId,
            "description" to connector.description,
            "isActive" to connector.isActive,
            "pollingEnabled" to connector.pollingEnabled,
            "pollingIntervalSeconds" to connector.pollingIntervalSeconds
        ))
        em.persist(ConnectorRevision().apply {
            this.connectorId = connectorId
            revision = nextRevision
            this.snapshot = snapshot
            createdBy = userId
        })
    }

    @DELETE
    @Path("/{id}")
    @Transactional
    /**
     * Removes, stops, or releases the requested state.
     */
    fun delete(@PathParam("id") id: String): Response {
        val connectorId = parseUuid(id)
            ?: return Response.status(400).entity(mapOf("error" to "Invalid connector id")).build()
        val connector = em.find(Connector::class.java, connectorId)
        val tenantId = getTenantIdFromToken()
        return if (connector != null) {
            val currentUser = getCurrentUser()
            if (tenantId != null && connector.tenant?.id?.toString() != tenantId) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (currentUser == null || !SecurityUtils.canAccessTenant(currentUser, connector.tenant?.id.toString())) {
                return Response.status(403).entity(mapOf("error" to "Forbidden")).build()
            }
            if (!SecurityUtils.hasAbility(currentUser, connector.tenant?.id.toString(), "connector:delete")) {
                return Response.status(403).entity(mapOf("error" to "Insufficient permissions")).build()
            }
            val connectorTenantId = connector.tenant?.id
                ?: return Response.status(400).entity(mapOf("error" to "Connector tenant not found")).build()
            val references = connectorReferenceSummaries(connectorTenantId, connectorId)
            if (references.isNotEmpty()) {
                return Response.status(409).entity(
                    mapOf(
                        "error" to "Connector is used by pipeline graphs",
                        "referenceCount" to references.size,
                        "references" to references.take(20)
                    )
                ).build()
            }
            val deletedId = connector.id
            val deletedType = connector.connectorType
            val deletedDir = connector.direction
            connector.delete()
            audit.record(
                currentUser.id,
                connectorTenantId,
                "connector.deleted",
                "connector",
                connectorId.toString(),
                mapOf("outcome" to "succeeded")
            )

            // Clean up connection managers
            if (deletedId != null) {
                val refreshMqtt = mqttConnectionManager
                val refreshWebSocket = webSocketConnectionManager
                val refreshPolling = connectorPollingService
                afterCommit.run {
                    when (deletedType) {
                        ConnectorType.MQTT -> if (deletedDir == Direction.INPUT) refreshMqtt.disconnectConnector(deletedId)
                        ConnectorType.WEBSOCKET -> if (deletedDir == Direction.INPUT) refreshWebSocket.disconnectConnector(deletedId)
                        else -> refreshPolling.cancelConnector(deletedId)
                    }
                }
            }

            Response.noContent().build()
        } else {
            Response.status(404).entity(mapOf("error" to "Connector not found")).build()
        }
    }
}
