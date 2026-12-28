package com.dataturntable.api

import com.dataturntable.test.TestAuthHelpers
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.nullValue
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
class SystemResourceTest {
    private val base = "/api/internal/v1/system"

    private fun request(token: String) = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)

    private val api = "/api/internal/v1"
    private val admin by lazy { TestAuthHelpers.createAdminToken() }

    private fun tenant(): String {
        val root = request(admin).get("$api/tenants").then().extract().jsonPath().getString("[0].id")
        return request(admin).body(mapOf("name" to "limits-${UUID.randomUUID()}", "parentId" to root)).post("$api/tenants").then().statusCode(201).extract().jsonPath().getString("id")
    }

    private fun account(tenant: String, email: String): String =
        request(admin).body(mapOf("email" to email, "password" to PASSWORD)).post("$api/auth-users?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")

    private fun tenantAdmin(tenant: String): String {
        val email = "sys-${UUID.randomUUID()}@example.org"
        val role = request(admin).body(mapOf("name" to "r-${UUID.randomUUID()}", "abilities" to listOf("tenant:manage", "pipeline:write"))).post("$api/roles?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        request(admin).body(mapOf("authUserId" to account(tenant, email), "roleId" to role)).post("$api/tenants/$tenant/memberships").then().statusCode(201)
        return given().contentType(ContentType.JSON).body(mapOf("email" to email, "password" to PASSWORD)).post("$api/auth/login").then().statusCode(200).extract().jsonPath().getString("token")
    }

    /** OPS-05: the limits of a tenant hold, and its own administrators cannot lift them. */
    @Test
    fun `limits are set by system administrators and enforced`() {
        val tenant = tenant()
        val user = tenantAdmin(tenant)
        val limits = """{"maxUsers":1,"maxPipelines":1}"""
        request(user).body(mapOf("quota" to limits)).patch("$api/tenants/$tenant").then().statusCode(403)
        request(admin).body(mapOf("quota" to limits)).patch("$api/tenants/$tenant").then().statusCode(200)
        request(user).body(mapOf("quota" to """{"maxPipelines":1,"maxUsers":1}""")).patch("$api/tenants/$tenant").then().statusCode(200)
        request(user).body(mapOf("name" to "one", "tenantId" to tenant)).post("$api/pipelines").then().statusCode(201)
        request(user).body(mapOf("name" to "two", "tenantId" to tenant)).post("$api/pipelines").then().statusCode(409)
        val role = request(admin).get("$api/roles?tenantId=$tenant").then().extract().jsonPath().getString("[0].id")
        request(admin).body(mapOf("authUserId" to account(tenant, "x-${UUID.randomUUID()}@example.org"), "roleId" to role)).post("$api/tenants/$tenant/memberships").then().statusCode(409)
    }

    private companion object { const val PASSWORD = "Password-123!" }

    @Test
    fun `only system administrators reach the system area`() {
        val token = tenantAdmin(tenant())
        request(token).get("$base/status").then().statusCode(403)
        request(token).get("$base/backups").then().statusCode(403)
        request(token).post("$base/backups").then().statusCode(403)
        request(token).body(mapOf("confirm" to "20260101T000000Z")).post("$base/backups/20260101T000000Z/restore").then().statusCode(403)
        request(token).delete("$base/backups/20260101T000000Z").then().statusCode(403)
        request(token).body(mapOf("enabled" to true)).put("$base/backups/schedule").then().statusCode(403)
        given().get("$base/status").then().statusCode(401)
    }

    @Test
    fun `without a destination nothing can be scheduled or started`() {
        val token = TestAuthHelpers.createAdminToken()
        request(token).get("$base/status").then().statusCode(200)
        request(token).get("$base/backups").then().statusCode(200).body("destination", nullValue()).body("schedule.enabled", equalTo(false)).body("items.size()", equalTo(0))
        request(token).post("$base/backups").then().statusCode(409)
        request(token).body(mapOf("enabled" to true)).put("$base/backups/schedule").then().statusCode(409)
        request(token).body(mapOf("time" to "late")).put("$base/backups/schedule").then().statusCode(400)
        request(token).body(mapOf("confirm" to "other")).post("$base/backups/20260101T000000Z/restore").then().statusCode(400)
    }
}
