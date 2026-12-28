package com.dataturntable.connectors

import com.dataturntable.config.RuntimeRoleConfig
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.transaction.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "connector_runtime_status")
class ConnectorRuntimeStatus {
    @Id @Column(name = "connector_id") var connectorId: UUID? = null
    @Column(nullable = false, columnDefinition = "TEXT") var checks: String = "[]"
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now()
}

/**
 * Connections and polls live in the ingest service that holds the connector's lease. It reports
 * their state here, because the service behind the UI is another process.
 */
@ApplicationScoped
class ConnectorRuntimeStatusStore(
    private val em: EntityManager,
    private val leases: ConnectorLeaseService,
    private val role: RuntimeRoleConfig,
    private val statusService: ConnectorStatusService,
) {
    private val json = com.dataturntable.json.JsonObjectMappers.create()

    /** The state of an active input: from this process if it runs the connector, else as reported. */
    @Transactional
    fun checks(connector: Connector): List<StatusCheckDto> {
        val lease = em.find(ConnectorRuntimeLease::class.java, connector.id)?.takeIf { it.leaseUntil.isAfter(Instant.now()) }
        val here = if (lease == null) role.isIngestEdge() else lease.ownerInstanceId == leases.currentInstanceId()
        if (here) return statusService.localChecks(connector)
        val reported = em.find(ConnectorRuntimeStatus::class.java, connector.id)
        if (lease == null) return listOf(StatusCheckDto("Connection", "WARN", "No ingest service runs this connector yet", null))
        if (reported == null || reported.updatedAt.isBefore(Instant.now().minus(MAX_AGE))) {
            return listOf(StatusCheckDto("Connection", "UNKNOWN", "The ingest service has not reported a state yet", null))
        }
        return json.readTree(reported.checks).map { StatusCheckDto(it.path("name").asText(), it.path("status").asText(), it.path("message").textValue(), it.path("detail").textValue()) }
    }

    @Scheduled(every = "10s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun publish() {
        if (role.ownsIngestRuntime()) report()
    }

    @Transactional
    fun report() {
        em.createQuery("SELECT c FROM Connector c WHERE c.id IN (SELECT l.connectorId FROM ConnectorRuntimeLease l WHERE l.ownerInstanceId = :me AND l.leaseUntil > :now)", Connector::class.java)
            .setParameter("me", leases.currentInstanceId()).setParameter("now", Instant.now()).resultList.forEach { connector ->
                val status = em.find(ConnectorRuntimeStatus::class.java, connector.id) ?: ConnectorRuntimeStatus().also { it.connectorId = connector.id; em.persist(it) }
                status.checks = json.writeValueAsString(statusService.localChecks(connector))
                status.updatedAt = Instant.now()
            }
    }

    private companion object {
        val MAX_AGE: Duration = Duration.ofSeconds(45)
    }
}
