package com.dataturntable.api

import com.dataturntable.connectors.Connector
import com.dataturntable.connectors.ConnectionUnavailableException
import com.dataturntable.connectors.ConnectorRuntimeService
import com.dataturntable.test.TestAuthHelpers
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItems
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** CON-09 to CON-11: IT owns endpoints and credentials, tenants use them within a grant. */
@QuarkusTest
class ConnectionResourceTest {
    @Inject lateinit var runtime: ConnectorRuntimeService
    @Inject lateinit var em: EntityManager

    private companion object { const val PASSWORD = "Password-123!" }

    private val base = "/api/internal/v1"
    private val admin by lazy { TestAuthHelpers.createAdminToken() }
    private fun api(token: String = admin): RequestSpecification = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)

    private fun tenant(): String {
        val root = api().get("$base/tenants").then().statusCode(200).extract().jsonPath().getString("[0].id")
        return api().body(mapOf("name" to "conn-${UUID.randomUUID()}", "parentId" to root)).post("$base/tenants").then().statusCode(201).extract().jsonPath().getString("id")
    }

    /** A tenant administrator who is not a system administrator. */
    private fun tenantAdmin(tenant: String): String {
        val email = "ta-${UUID.randomUUID()}@example.org"
        val role = api().body(mapOf("name" to "ta-${UUID.randomUUID()}", "abilities" to listOf("tenant:manage", "connector:read", "connector:write", "connector:delete")))
            .post("$base/roles?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        val user = api().body(mapOf("email" to email, "password" to PASSWORD)).post("$base/auth-users?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        api().body(mapOf("authUserId" to user, "roleId" to role)).post("$base/tenants/$tenant/memberships").then().statusCode(201)
        return given().contentType(ContentType.JSON).body(mapOf("email" to email, "password" to PASSWORD)).post("$base/auth/login").then().statusCode(200).extract().jsonPath().getString("token")
    }

    private fun connection(type: String = "REST", config: Map<String, Any?> = mapOf("baseUrl" to "https://api.example.com", "authToken" to "TOP-SECRET")): String =
        api().body(mapOf("name" to "ERP ${UUID.randomUUID()}", "connectorType" to type, "config" to config)).post("$base/connections").then().log().ifValidationFails().statusCode(201).extract().jsonPath().getString("id")

    private fun grant(connection: String, tenant: String, vararg fields: Pair<String, Any?>) =
        api().body(mapOf(*fields)).put("$base/connections/$connection/grants/$tenant").then().statusCode(200)

    private fun connectorBody(connection: String?, config: Map<String, Any?>, direction: String = "OUTPUT") =
        mapOf("name" to "c-${UUID.randomUUID()}", "connectorType" to "REST", "direction" to direction, "connectionId" to connection, "config" to config)

    private fun effective(connector: String): Map<String, Any?> = QuarkusTransaction.requiringNew().call {
        runtime.resolveRuntimeConfig(em.find(Connector::class.java, UUID.fromString(connector)))
    }

    @Test
    fun `a connector on a grant runs with the connection's credentials and nobody can read them`() {
        val tenant = tenant(); val user = tenantAdmin(tenant); val connection = connection()
        api().get("$base/connections").then().statusCode(200).body(not(containsString("TOP-SECRET")))
        val body = connectorBody(connection, mapOf("path" to "/v1/meters/readings"))
        api(user).body(body).post("$base/connectors?tenantId=$tenant").then().statusCode(400).body("error", containsString("not granted"))

        grant(connection, tenant, "scopePrefix" to "v1/meters")
        val granted = api(user).get("$base/connections/granted?tenantId=$tenant").then().statusCode(200).body("items", hasSize<Any>(1)).body("items[0].tenantFields", hasItems("path", "method"))
            .extract().asString()
        assertFalse("TOP-SECRET" in granted || "api.example.com" in granted, granted)

        val connector = api(user).body(body).post("$base/connectors?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        assertEquals(mapOf("path" to "/v1/meters/readings", "baseUrl" to "https://api.example.com", "authToken" to "TOP-SECRET"), effective(connector))
        api(user).get("$base/connectors/$connector").then().statusCode(200).body("connectionId", equalTo(connection)).body(not(containsString("TOP-SECRET")))
    }

    @Test
    fun `a tenant can redirect neither the endpoint nor the path`() {
        val tenant = tenant(); val user = tenantAdmin(tenant); val connection = connection()
        grant(connection, tenant, "scopePrefix" to "v1/meters", "direction" to "OUTPUT")
        fun refused(config: Map<String, Any?>, message: String, direction: String = "OUTPUT") = api(user).body(connectorBody(connection, config, direction))
            .post("$base/connectors?tenantId=$tenant").then().statusCode(400).body("error", containsString(message))
        refused(mapOf("path" to "/v1/meters", "baseUrl" to "https://attacker.example"), "baseUrl")
        refused(mapOf("path" to "/v1/meters", "headers" to mapOf("Host" to "x")), "headers")
        refused(mapOf("path" to "/v1/users"), "scope")
        refused(mapOf("path" to "/v1/meters"), "OUTPUT only", "INPUT")

        val connector = api(user).body(connectorBody(connection, mapOf("path" to "/v1/meters"))).post("$base/connectors?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        api(user).body(mapOf("name" to "moved", "config" to mapOf("path" to "/v1/users"))).patch("$base/connectors/$connector").then().statusCode(400)
        api(user).get("$base/connectors/$connector").then().body("config.path", equalTo("/v1/meters")).body("name", not(equalTo("moved")))
        // Switching to settings of its own must not take the connection's secrets along.
        api(user).body(mapOf("connectionId" to null, "config" to mapOf("baseUrl" to "https://other.example.com", "path" to "/x"))).patch("$base/connectors/$connector").then().statusCode(200)
        assertEquals(setOf("baseUrl", "path"), effective(connector).keys)
    }

    @Test
    fun `access ends with the grant, its validity and the connection`() {
        val tenant = tenant(); val user = tenantAdmin(tenant); val connection = connection()
        grant(connection, tenant)
        val connector = api().body(connectorBody(connection, mapOf("path" to "/x"))).post("$base/connectors?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        fun blocked() = assertThrows(ConnectionUnavailableException::class.java) { effective(connector) }
        effective(connector)
        grant(connection, tenant, "validUntil" to Instant.now().minusSeconds(1).toString()); blocked()
        grant(connection, tenant, "validFrom" to Instant.now().plusSeconds(3600).toString()); blocked()
        grant(connection, tenant, "scopePrefix" to "y"); blocked()
        grant(connection, tenant); effective(connector)
        api().body(mapOf("isActive" to false)).patch("$base/connections/$connection").then().statusCode(200); blocked()
        api().body(mapOf("isActive" to true)).patch("$base/connections/$connection").then().statusCode(200); effective(connector)
        api().delete("$base/connections/$connection").then().statusCode(409)
        api().delete("$base/connections/$connection/grants/$tenant").then().statusCode(204); blocked()
        api().post("$base/connectors/$connector/test").then().statusCode(200).body("ok", equalTo(false)).body("message", containsString("not granted"))
        api(user).delete("$base/connectors/$connector").then().statusCode(204)
        api().delete("$base/connections/$connection").then().statusCode(204)
        val trail = api().get("$base/audit?resourceType=connection&resourceId=$connection&limit=50").then().statusCode(200).extract().jsonPath().getList<String>("items.action").toSet()
        assertEquals(setOf("connection.created", "connection.granted", "connection.grant.updated", "connection.updated", "connection.revoked", "connection.deleted"), trail)
    }

    @Test
    fun `an empty credential keeps the stored one, null removes it`() {
        val connection = connection()
        fun patch(config: Map<String, Any?>) = api().body(mapOf("config" to config)).patch("$base/connections/$connection").then().statusCode(200)
        patch(mapOf("baseUrl" to "https://new.example.com", "authToken" to "")).body("storedSecrets", equalTo(listOf("authToken"))).body("config.baseUrl", equalTo("https://new.example.com"))
        patch(mapOf("baseUrl" to "https://new.example.com", "authToken" to null)).body("storedSecrets", hasSize<Any>(0))
        api().body(mapOf("config" to mapOf("path" to "/x"))).patch("$base/connections/$connection").then().statusCode(400).body("error", containsString("baseUrl"))
        api().body(mapOf("name" to "m", "connectorType" to "MQTT", "config" to mapOf("broker" to "mqtt://u:p@broker"))).post("$base/connections").then().statusCode(400)
    }

    @Test
    fun `a request is answered once and leads to the grant`() {
        val tenant = tenant(); val user = tenantAdmin(tenant); val other = tenantAdmin(tenant())
        val body = mapOf("connectorType" to "REST", "subject" to "Meter API", "details" to "Read-only access to /v1/meters")
        fun ask() = api(user).body(body).post("$base/connections/requests?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        val first = ask()
        api(other).body(body).post("$base/connections/requests?tenantId=$tenant").then().statusCode(403)
        api(other).get("$base/connections/requests?tenantId=$tenant").then().statusCode(403)
        api(user).get("$base/connections/requests").then().statusCode(403)
        api(other).post("$base/connections/requests/$first/withdraw").then().statusCode(403)
        api().get("$base/connections/requests?status=OPEN").then().statusCode(200).body("id", hasItems(first))

        val connection = connection()
        val grant = mapOf("connectionId" to connection, "scopePrefix" to "v1/meters", "answer" to "Done")
        api(user).body(grant).post("$base/connections/requests/$first/grant").then().statusCode(403)
        api().body(grant).post("$base/connections/requests/$first/grant").then().statusCode(200).body("status", equalTo("GRANTED"))
        api().body(grant).post("$base/connections/requests/$first/grant").then().statusCode(409)
        api(user).get("$base/connections/granted?tenantId=$tenant").then().body("items.id", equalTo(listOf(connection)))

        val second = ask()
        api().body(emptyMap<String, Any>()).post("$base/connections/requests/$second/reject").then().statusCode(400)
        api().body(mapOf("answer" to "Use the export")).post("$base/connections/requests/$second/reject").then().statusCode(200)
        api(user).get("$base/connections/requests?tenantId=$tenant").then().body("status", equalTo(listOf("REJECTED", "GRANTED"))).body("answer", equalTo(listOf("Use the export", "Done")))
        val third = ask()
        api(user).post("$base/connections/requests/$third/withdraw").then().statusCode(200).body("status", equalTo("WITHDRAWN"))
    }

    @Test
    fun `tenant administrators cannot manage connections`() {
        val tenant = tenant(); val user = tenantAdmin(tenant); val connection = connection()
        api(user).get("$base/connections").then().statusCode(403)
        api(user).body(mapOf("name" to "x", "connectorType" to "REST", "config" to mapOf("baseUrl" to "https://x.example"))).post("$base/connections").then().statusCode(403)
        api(user).body(mapOf("name" to "x")).patch("$base/connections/$connection").then().statusCode(403)
        api(user).body(emptyMap<String, Any>()).put("$base/connections/$connection/grants/$tenant").then().statusCode(403)
        api(user).post("$base/connections/$connection/test").then().statusCode(403)
        api(user).delete("$base/connections/$connection").then().statusCode(403)
    }

    /** CON-12: the bundled broker has one topic tree for all tenants. */
    @Test
    fun `tenants give broker users topics of their own only`() {
        val tenant = tenant(); val user = tenantAdmin(tenant); val name = "dev-${UUID.randomUUID()}"
        fun create(token: String, tenant: String, username: String, vararg topics: String) = api(token).body(mapOf("name" to "u-${UUID.randomUUID()}", "username" to username, "allowedTopics" to topics.toList()))
            .post("$base/connectors/mqtt/credentials?tenantId=$tenant").then()
        listOf("#", "tenants/#", "tenants/${UUID.randomUUID()}/#", "+/$tenant/#").forEach { create(user, tenant, name, it).statusCode(403) }
        listOf("a#", "\$CONTROL/#").forEach { create(admin, tenant, name, it).statusCode(400) }
        create(admin, tenant, "dataturntable-admin", "x").statusCode(409)
        val id = create(admin, tenant, name, "plant/7/#").statusCode(201).extract().jsonPath().getString("id")
        create(admin, tenant(), name, "y").statusCode(409)

        fun patch(vararg topics: String) = api(user).body(mapOf("name" to "renamed", "allowedTopics" to topics.toList())).patch("$base/connectors/mqtt/credentials/$id").then()
        patch("plant/7/#", "tenants/$tenant/#").statusCode(200)
        patch("plant/#").statusCode(403)
        api(user).get("$base/connectors/mqtt/credentials?tenantId=$tenant").then().body("[0].allowedTopics", equalTo(listOf("plant/7/#", "tenants/$tenant/#")))
    }
}
