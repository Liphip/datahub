package com.dataturntable.connectors

import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.Connector.Direction
import com.dataturntable.tenant.Tenant
import jakarta.persistence.*
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction
import java.time.Instant
import java.util.UUID

/** CON-09: endpoint and credentials of an external system. Owned by the installation, not by a tenant. */
@Entity
@Table(name = "connections")
class ExternalConnection {
    @Id @GeneratedValue(strategy = GenerationType.UUID) var id: UUID? = null
    @Column(nullable = false, unique = true, length = 120) var name: String = ""
    @Enumerated(EnumType.STRING) @Column(name = "connector_type", nullable = false) var connectorType: ConnectorType = ConnectorType.MQTT
    /** Encrypted JSON, credentials included. Only [ConnectionService] decrypts it. */
    @Column(nullable = false, columnDefinition = "TEXT") var config: String = ""
    @Column(length = 500) var description: String? = null
    @Column(name = "is_active", nullable = false) var isActive: Boolean = true
    @Column(name = "created_by") var createdBy: UUID? = null
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now()
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now()
}

/** CON-10: a tenant may build connectors on a connection, within a scope and for a time. */
@Entity
@Table(name = "connection_grants", uniqueConstraints = [UniqueConstraint(columnNames = ["connection_id", "tenant_id"])])
class ConnectionGrant {
    @Id @GeneratedValue(strategy = GenerationType.UUID) var id: UUID? = null
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "connection_id") @OnDelete(action = OnDeleteAction.CASCADE)
    lateinit var connection: ExternalConnection
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "tenant_id") @OnDelete(action = OnDeleteAction.CASCADE)
    lateinit var tenant: Tenant
    /** Topic, path, folder, object prefix or table namespace the tenant must stay below; null: everything. */
    @Column(name = "scope_prefix", length = 500) var scopePrefix: String? = null
    /** Null: both directions. */
    @Enumerated(EnumType.STRING) @Column(length = 10) var direction: Direction? = null
    @Column(name = "valid_from") var validFrom: Instant? = null
    /** Exclusive. */
    @Column(name = "valid_until") var validUntil: Instant? = null
    @Column(name = "granted_by") var grantedBy: UUID? = null
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now()
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now()

    fun isValidAt(at: Instant): Boolean = (validFrom == null || !at.isBefore(validFrom)) && (validUntil == null || at.isBefore(validUntil))
}

/** CON-11: a tenant asks for a connection; a system administrator grants or rejects. */
@Entity
@Table(name = "connection_requests")
class ConnectionRequest {
    enum class Status { OPEN, GRANTED, REJECTED, WITHDRAWN }

    @Id @GeneratedValue(strategy = GenerationType.UUID) var id: UUID? = null
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "tenant_id") @OnDelete(action = OnDeleteAction.CASCADE)
    lateinit var tenant: Tenant
    @Enumerated(EnumType.STRING) @Column(name = "connector_type", nullable = false) var connectorType: ConnectorType = ConnectorType.MQTT
    @Column(nullable = false, length = 120) var subject: String = ""
    @Column(nullable = false, length = 4000) var details: String = ""
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) var status: Status = Status.OPEN
    @Column(length = 4000) var answer: String? = null
    @Column(name = "connection_id") var connectionId: UUID? = null
    @Column(name = "requested_by") var requestedBy: UUID? = null
    @Column(name = "processed_by") var processedBy: UUID? = null
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now()
    @Column(name = "processed_at") var processedAt: Instant? = null
}
