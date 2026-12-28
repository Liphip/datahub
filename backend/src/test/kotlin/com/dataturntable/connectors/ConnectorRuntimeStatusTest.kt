package com.dataturntable.connectors

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.test.TestAuthHelpers
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** The UI asks a process that does not run the connectors; it once reported each of them as not connected. */
@QuarkusTest
class ConnectorRuntimeStatusTest {
    @Inject lateinit var em: EntityManager
    @Inject lateinit var leases: ConnectorLeaseService
    @Inject lateinit var statusService: ConnectorStatusService
    @Inject lateinit var store: ConnectorRuntimeStatusStore
    private lateinit var id: UUID

    @BeforeEach
    fun setUp() {
        val tenantId = given().header("Authorization", "Bearer ${TestAuthHelpers.createAdminToken()}").get("/api/internal/v1/tenants").then().extract().jsonPath().getString("[0].id")
        id = QuarkusTransaction.requiringNew().call {
            Connector().apply {
                tenant = em.find(com.dataturntable.tenant.Tenant::class.java, UUID.fromString(tenantId)); name = "status ${UUID.randomUUID()}"
                connectorType = Connector.ConnectorType.MQTT; direction = Connector.Direction.INPUT; config = "{}"; isActive = true; createdAt = Instant.now()
            }.also(em::persist).id!!
        }
    }

    @AfterEach
    fun tearDown() = QuarkusTransaction.requiringNew().run {
        listOf(ConnectorRuntimeStatus::class.java, ConnectorRuntimeLease::class.java, Connector::class.java).forEach { type -> em.find(type, id)?.let(em::remove) }
    }

    private fun lease(owner: String) = QuarkusTransaction.requiringNew().run {
        val lease = em.find(ConnectorRuntimeLease::class.java, id) ?: ConnectorRuntimeLease().also { it.connectorId = id; em.persist(it) }
        lease.ownerInstanceId = owner; lease.leaseUntil = Instant.now().plusSeconds(60)
    }

    private fun seenBy(role: String): Pair<String, String> = QuarkusTransaction.requiringNew().call {
        val check = ConnectorRuntimeStatusStore(em, leases, RuntimeRoleConfig(role, true), statusService).checks(em.find(Connector::class.java, id)).first()
        check.name to check.status
    }

    @Test
    fun `other services show what the owner of the lease reported, while it is recent`() {
        assertEquals("Connection" to "WARN", seenBy("control-api"))
        assertEquals("Broker connection" to "ERROR", seenBy("all"))
        lease(leases.currentInstanceId())
        store.report()
        lease("another-instance")
        QuarkusTransaction.requiringNew().run { em.find(ConnectorRuntimeStatus::class.java, id).checks = """[{"name":"Broker connection","status":"OK","message":"Connected","detail":null}]""" }
        assertEquals("Broker connection" to "OK", seenBy("control-api"))
        QuarkusTransaction.requiringNew().run { em.find(ConnectorRuntimeStatus::class.java, id).updatedAt = Instant.now().minusSeconds(120) }
        assertEquals("Connection" to "UNKNOWN", seenBy("control-api"))
    }
}
