package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.ConnectionGrant
import com.dataturntable.connectors.ConnectionService
import com.dataturntable.connectors.Connector
import com.dataturntable.connectors.ConnectorRuntimeService
import com.dataturntable.connectors.ExternalConnection
import com.dataturntable.test.TestAuthHelpers
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.equalTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The buffer between runs and a lakehouse target, with a minimal S3 server that can be switched off. */
@QuarkusTest
class ConnectorBatchWriterTest {
    @Inject lateinit var writer: ConnectorBatchWriter
    @Inject lateinit var runtime: ConnectorRuntimeService
    @Inject lateinit var connections: ConnectionService
    @Inject lateinit var em: EntityManager

    private val mapper = ObjectMapper()
    private val objects = ConcurrentHashMap<String, ByteArray>()
    @Volatile private var available = true
    private lateinit var server: HttpServer
    private lateinit var token: String
    private lateinit var tenantId: String

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                val body = x.requestBody.readBytes()
                if (available && x.requestMethod == "PUT") objects[x.requestURI.path] = body
                x.sendResponseHeaders(if (available) 200 else 403, -1)
                x.close()
            }
            start()
        }
        token = TestAuthHelpers.createAdminToken()
        tenantId = api().get("/api/internal/v1/tenants").then().statusCode(200).extract().jsonPath().getString("[0].id")
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        QuarkusTransaction.requiringNew().run {
            em.createQuery("DELETE FROM ConnectorDelivery d").executeUpdate()
            em.createQuery("DELETE FROM ConnectorDeliveryBatch b").executeUpdate()
        }
    }

    private fun api() = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)

    private fun connector(extra: Map<String, Any?> = emptyMap()): Connector {
        val config = mapOf("endpoint" to "http://127.0.0.1:${server.address.port}", "bucket" to "lake", "format" to "jsonl", "partitionByDay" to false,
            "accessKeyId" to "key", "flushSeconds" to 60) + extra
        val id = QuarkusTransaction.requiringNew().call {
            Connector().apply {
                tenant = em.find(com.dataturntable.tenant.Tenant::class.java, UUID.fromString(tenantId))
                name = "lake ${UUID.randomUUID()}"; connectorType = Connector.ConnectorType.S3; direction = Connector.Direction.OUTPUT
                this.config = mapper.writeValueAsString(config + ("secretAccessKey" to "secret")); isActive = true; createdAt = Instant.now()
            }.also { em.persist(it) }.id!!
        }
        return QuarkusTransaction.requiringNew().call { em.find(Connector::class.java, id).also { it.tenant?.id } }
    }

    private fun deliver(c: Connector, data: Any?, key: String) = runtime.deliverViaConnector(c, emptyMap(), data, key)
    private fun lines() = objects.values.flatMap { String(it).lines() }.filter { it.startsWith("{") } // the SDK signs the body in chunks

    @Test
    fun `deliveries of many runs become one object, and a repeated delivery is ignored`() {
        val c = connector()
        deliver(c, mapOf("v" to 1), "run1:out")
        deliver(c, listOf(mapOf("v" to 2), mapOf("v" to 3)), "run2:out")
        deliver(c, mapOf("v" to 1), "run1:out")
        assertEquals(0, writer.flush(Instant.now()), "not due before flushSeconds")
        assertEquals(1, writer.flush(Instant.now().plusSeconds(61)))
        assertEquals(1, objects.size)
        assertEquals(listOf("""{"v":1}""", """{"v":2}""", """{"v":3}"""), lines())
        deliver(c, mapOf("v" to 1), "run1:out")
        assertEquals(0, writer.flush(Instant.now().plusSeconds(200)), "delivered keys stay known")
    }

    @Test
    fun `an unavailable target keeps the batch and writes it under the same name later`() {
        val c = connector()
        available = false
        deliver(c, mapOf("v" to 1), "a")
        assertEquals(0, writer.flush(Instant.now().plusSeconds(61)))
        val status = writer.status(c.id!!)
        assertEquals(1, status.waitingRecords)
        assertNotNull(status.lastError)
        val batch = QuarkusTransaction.requiringNew().call { em.createQuery("SELECT b.id FROM ConnectorDeliveryBatch b", UUID::class.java).singleResult }
        available = true
        assertEquals(1, writer.flush(Instant.now().plusSeconds(120)))
        assertEquals(setOf("/lake/$batch.jsonl"), objects.keys)
        assertNull(writer.status(c.id!!).lastError)
    }

    @Test
    fun `a disabled connector keeps its data without trying`() {
        val c = connector()
        deliver(c, mapOf("v" to 1), "a")
        QuarkusTransaction.requiringNew().run { em.find(Connector::class.java, c.id).isActive = false }
        assertEquals(0, writer.flush(Instant.now().plusSeconds(61)))
        assertEquals(1, writer.status(c.id!!).waitingRecords)
    }

    @Test
    fun `data waits while the grant of its connection has ended`() {
        val c = connector()
        deliver(c, mapOf("v" to 1), "a")
        val grant = QuarkusTransaction.requiringNew().call {
            val connection = ExternalConnection().apply { name = "lake ${UUID.randomUUID()}"; connectorType = Connector.ConnectorType.S3
                config = connections.seal(mapOf("endpoint" to "http://127.0.0.1:${server.address.port}", "bucket" to "granted", "accessKeyId" to "k", "secretAccessKey" to "s")) }
            em.persist(connection)
            em.find(Connector::class.java, c.id).apply { connectionId = connection.id; config = mapper.writeValueAsString(mapOf("format" to "jsonl", "partitionByDay" to false)) }
            ConnectionGrant().apply { this.connection = connection; tenant = em.find(com.dataturntable.tenant.Tenant::class.java, UUID.fromString(tenantId)); validUntil = Instant.now().minusSeconds(5) }
                .also { em.persist(it) }.id
        }
        assertEquals(0, writer.flush(Instant.now().plusSeconds(61)))
        assertEquals(1, writer.status(c.id!!).waitingRecords)
        assertNull(writer.status(c.id!!).lastError)
        QuarkusTransaction.requiringNew().run { em.find(ConnectionGrant::class.java, grant).validUntil = null }
        assertEquals(1, writer.flush(Instant.now().plusSeconds(61)))
        assertTrue(objects.keys.single().startsWith("/granted/"), "${objects.keys}")
    }

    @Test
    fun `records that do not fit are set apart, listed and can be retried`() {
        val c = connector(mapOf("format" to "parquet", "timestampField" to "at"))
        deliver(c, listOf(mapOf("at" to "2026-12-28T10:00:00Z"), mapOf("at" to "yesterday")), "a")
        assertEquals(1, writer.flush(Instant.now().plusSeconds(61)))
        assertEquals(1, objects.size)
        api().get("/api/internal/v1/connectors/${c.id}/rejected").then().statusCode(200)
            .body("size()", equalTo(1)).body("[0].records", equalTo(1)).body("[0].error", containsString("yesterday"))
        api().get("/api/internal/v1/connectors/${c.id}/status").then().statusCode(200).body("checks.name", org.hamcrest.CoreMatchers.hasItem("Rejected"))
        api().post("/api/internal/v1/connectors/${c.id}/rejected/retry").then().statusCode(200).body("deliveries", equalTo(1))
        assertEquals(1, writer.status(c.id!!).waitingRecords)
        writer.flush(Instant.now().plusSeconds(200))
        api().delete("/api/internal/v1/connectors/${c.id}/rejected").then().statusCode(200).body("deliveries", equalTo(1))
        assertEquals(0, writer.status(c.id!!).failedRecords)
    }

    @Test
    fun `the API refuses unsafe settings and inline keys`() {
        fun create(type: String, config: Map<String, Any?>) = api().body(mapOf("name" to "x${UUID.randomUUID()}", "tenantId" to tenantId, "connectorType" to type, "direction" to "OUTPUT", "config" to config))
            .post("/api/internal/v1/connectors").then()
        create("JDBC", mapOf("engine" to "postgresql", "host" to "db?x=y", "table" to "t")).statusCode(400)
        create("ICEBERG", mapOf("catalogUri" to "http://169.254.169.254/", "table" to "a.b")).statusCode(400)
        create("S3", mapOf("bucket" to "b", "secretAccessKey" to "x")).statusCode(400).body(containsString("secretRefs"))
        val id = create("S3", mapOf("bucket" to "b", "accessKeyId" to "AKIA1")).statusCode(201).extract().jsonPath().getString("id")
        api().get("/api/internal/v1/connectors/$id").then().body("config.accessKeyId", equalTo("AKIA1"))
        api().delete("/api/internal/v1/connectors/$id").then().statusCode(204)
    }
}
