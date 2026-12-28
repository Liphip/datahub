package com.dataturntable.api

import com.dataturntable.events.ConsumerDeadLetterService
import com.dataturntable.engine.PipelineLogWriter
import com.dataturntable.pipeline.Pipeline
import com.dataturntable.pipeline.TriggerType
import com.dataturntable.test.TestAuthHelpers
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.hasItem
import org.hamcrest.CoreMatchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
class EventDlqResourceTest {

    @Inject
    lateinit var deadLetters: ConsumerDeadLetterService

    @Inject
    lateinit var em: EntityManager

    @Inject
    lateinit var logWriter: PipelineLogWriter

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var messaging: InMemoryConnector

    private val token by lazy { TestAuthHelpers.createAdminToken() }
    private fun api() = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)
    private fun tenant(): String = api().get("/api/internal/v1/tenants").then().extract().jsonPath().getString("[0].id")
    private fun pipeline(tenantId: String): UUID = QuarkusTransaction.requiringNew().call {
        Pipeline().apply {
            tenant = em.find(com.dataturntable.tenant.Tenant::class.java, UUID.fromString(tenantId))
            name = "dlq ${UUID.randomUUID()}"; graphDefinition = "{}"; isActive = true
        }.also { em.persist(it) }.id!!
    }
    private fun letter(message: String, channel: String = "pipeline-input"): UUID =
        UUID.randomUUID().also { deadLetters.record(channel, message, "Pipeline not found", it) }
    private fun message(run: UUID, pipeline: UUID, tenant: String) =
        """{"runId":"$run","pipelineId":"$pipeline","triggerType":"DATA","data":{"_tenantId":"$tenant","password":"hunter2","_pipelineVersionId":"x"}}"""
    private fun requeue(id: UUID, target: UUID? = null) = api().body(if (target == null) "{}" else """{"pipelineId":"$target"}""")
        .post("/api/internal/v1/events/dlq/$id/requeue").then()

    @Test
    fun `a record for a deleted pipeline is requeued unredacted to another pipeline of its tenant, once`() {
        val sink = messaging.sink<String>("pipeline-commands").also { it.clear() }
        val tenantId = tenant()
        val run = UUID.randomUUID()
        val id = letter(message(run, UUID.randomUUID(), tenantId))
        requeue(id).statusCode(409).body("error", containsString("no longer exists"))
        val target = pipeline(tenantId)
        requeue(id, target).statusCode(200)
        val sent = com.fasterxml.jackson.databind.ObjectMapper().readTree(sink.received().single().payload)
        assertEquals(target.toString(), sent["pipelineId"].asText())
        assertEquals(run.toString(), sent["runId"].asText())
        assertEquals("hunter2", sent["data"]["password"].asText())
        assertTrue(!sent["data"].has("_pipelineVersionId"))
        requeue(id, target).statusCode(409).body("error", containsString("Already requeued"))
        assertEquals(1, sink.received().size)
        api().delete("/api/internal/v1/events/dlq/$id").then().statusCode(204)
        api().delete("/api/internal/v1/events/dlq/$id").then().statusCode(404)
    }

    @Test
    fun `a record cannot be moved to another tenant, and unreadable ones are refused`() {
        val id = letter(message(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID().toString()))
        requeue(id, pipeline(tenant())).statusCode(409).body("error", containsString("another tenant"))
        requeue(letter("not json")).statusCode(409).body("error", containsString("not readable"))
        requeue(UUID.randomUUID()).statusCode(404)
    }

    @Test
    fun `a record given up by an executor can be claimed again after requeueing`() {
        val tenantId = tenant()
        val target = pipeline(tenantId)
        val run = UUID.randomUUID()
        assertTrue(logWriter.claimRun(run, target, source = PipelineLogWriter.RecordSource(0, 5)))
        requeue(letter(message(run, target, tenantId), ConsumerDeadLetterService.GIVEN_UP_CHANNEL)).statusCode(200)
        assertTrue(logWriter.claimRun(run, target, source = PipelineLogWriter.RecordSource(0, 9)))
        logWriter.markSuccess(run, null)
        requeue(letter(message(run, target, tenantId), ConsumerDeadLetterService.GIVEN_UP_CHANNEL)).statusCode(409)
    }

    @Test
    fun `platform administrator can inspect redacted dead letters`() {
        deadLetters.record("pipeline-input", """{"runId":"x","password":"hunter2"}""", "Pipeline not found")
        given().header("Authorization", "Bearer ${TestAuthHelpers.createAdminToken()}")
            .`when`().get("/api/internal/v1/events/dlq/consumer")
            .then().statusCode(200)
            .body("error", hasItem("Pipeline not found"))
            .body("payload", hasItem(containsString("[REDACTED]")))
            .body("payload", not(hasItem(containsString("hunter2"))))
    }

    @Test
    fun `dead letters require authentication`() {
        given().`when`().get("/api/internal/v1/events/dlq").then().statusCode(401)
    }
}
