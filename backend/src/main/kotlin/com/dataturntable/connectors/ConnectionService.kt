package com.dataturntable.connectors

import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.security.EncryptionUtils
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import java.time.Instant
import java.util.UUID

/** The connector cannot run: its connection is switched off, or the grant is missing, expired or too narrow. */
class ConnectionUnavailableException(message: String) : IllegalStateException(message)

/** Puts a connector on a granted connection together at the moment it is used. */
@ApplicationScoped
class ConnectionService {
    @PersistenceContext lateinit var em: EntityManager

    private val json = com.dataturntable.json.JsonObjectMappers.create()

    fun config(connection: ExternalConnection): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return json.readValue(EncryptionUtils.decrypt(connection.config), Map::class.java) as Map<String, Any?>
    }

    fun seal(config: Map<String, Any?>): String = EncryptionUtils.encrypt(json.writeValueAsString(config))

    fun grant(connectionId: UUID, tenantId: UUID): ConnectionGrant? = em.createQuery(
        "SELECT g FROM ConnectionGrant g WHERE g.connection.id = :c AND g.tenant.id = :t", ConnectionGrant::class.java)
        .setParameter("c", connectionId).setParameter("t", tenantId).resultList.firstOrNull()

    /**
     * The settings a connector runs with: its own ones that a tenant may set, and those of the
     * connection, which win. Checked at every use, so that a revoked or expired grant ends the
     * access without touching the connector.
     */
    fun effective(connector: Connector, own: Map<String, Any?>, now: Instant = Instant.now()): Map<String, Any?> {
        val connectionId = connector.connectionId ?: return own - TOPIC_PREFIX
        val type = connector.connectorType ?: throw ConnectionUnavailableException("Connector type missing")
        val tenantId = connector.tenant?.id ?: throw ConnectionUnavailableException("Connector tenant missing")
        val connection = em.find(ExternalConnection::class.java, connectionId) ?: throw ConnectionUnavailableException("The connection does not exist")
        val grant = grant(connectionId, tenantId)
        if (grant == null || !grant.isValidAt(now)) throw ConnectionUnavailableException("The connection '${connection.name}' is not granted to this tenant (any more)")
        if (!connection.isActive) throw ConnectionUnavailableException("The connection '${connection.name}' is switched off")
        if (connection.connectorType != type) throw ConnectionUnavailableException("The connection '${connection.name}' is not of type $type")
        if (grant.direction != null && grant.direction != connector.direction) {
            throw ConnectionUnavailableException("The connection '${connection.name}' is granted for ${grant.direction} only")
        }
        val merged = own.filterKeys { it in ConnectionScope.tenantFields(type) } + config(connection)
        ConnectionScope.violation(type, grant.scopePrefix, merged)?.let { throw ConnectionUnavailableException(it) }
        return if (type == ConnectorType.MQTT && grant.scopePrefix != null) merged + (TOPIC_PREFIX to grant.scopePrefix) else merged
    }

    companion object {
        /** Carries the granted topic prefix to the MQTT client; never read from a connector's own settings. */
        const val TOPIC_PREFIX = "_grantedTopicPrefix"
    }
}
