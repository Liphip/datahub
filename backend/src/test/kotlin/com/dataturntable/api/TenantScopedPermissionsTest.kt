package com.dataturntable.api

import com.dataturntable.auth.User
import com.dataturntable.test.TestAuthHelpers
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.hamcrest.CoreMatchers.hasItem
import org.hamcrest.CoreMatchers.not
import org.junit.jupiter.api.Test
import java.util.UUID

/** A role counts only in the tenant it was assigned in, and nobody passes on more than they hold. */
@QuarkusTest
class TenantScopedPermissionsTest {
    @Inject lateinit var em: EntityManager
    private val base = "/api/internal/v1"
    private val admin by lazy { TestAuthHelpers.createAdminToken() }
    private fun api(token: String = admin) = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)

    private fun tenant(): String {
        val root = api().get("$base/tenants").then().statusCode(200).extract().jsonPath().getString("[0].id")
        return api().body(mapOf("name" to "scoped-${UUID.randomUUID()}", "parentId" to root))
            .post("$base/tenants").then().statusCode(201).extract().jsonPath().getString("id")
    }

    private fun role(tenant: String, name: String): String =
        api().get("$base/roles?tenantId=$tenant").then().statusCode(200).extract().jsonPath().getString("find { it.name == '$name' }.id")

    private fun join(user: String, tenant: String, role: String) =
        api().body(mapOf("authUserId" to user, "roleId" to role(tenant, role))).post("$base/tenants/$tenant/memberships").then().statusCode(201)

    private val password = "Scoped-pass-12345"
    private fun user(tenant: String, email: String): String =
        api().body(mapOf("email" to email, "password" to password)).post("$base/auth-users?tenantId=$tenant")
            .then().statusCode(201).extract().jsonPath().getString("id")

    private fun login(email: String, tenant: String): String =
        given().contentType(ContentType.JSON).body(mapOf("email" to email, "password" to password, "tenantId" to tenant))
            .post("$base/auth/login").then().statusCode(200).extract().jsonPath().getString("token")

    @Test
    fun `an administrator of one tenant stays a viewer in another`() {
        val a = tenant(); val b = tenant()
        val email = "scoped-${UUID.randomUUID()}@example.test"
        val id = user(a, email)
        join(id, a, "Tenant Admin"); join(id, b, "Viewer")
        val token = login(email, b)

        api(token).body(mapOf("name" to "allowed")).post("$base/pipelines?tenantId=$a").then().statusCode(201)
        api(token).get("$base/pipelines?tenantId=$b").then().statusCode(200)
        api(token).body(mapOf("name" to "refused")).post("$base/pipelines?tenantId=$b").then().statusCode(403)
        api(token).body(mapOf("name" to "refused", "moduleType" to "PROCESSING")).post("$base/modules?tenantId=$b").then().statusCode(403)
        api(token).get("$base/api-keys?tenantId=$b").then().statusCode(403)
        api(token).get("$base/tenants/$b/memberships").then().statusCode(403)
        // The UI decides from this list which actions to offer.
        api(token).get("$base/auth/me").then().statusCode(200).body("abilities", hasItem("pipeline:read"))
            .body("abilities", not(hasItem("pipeline:write")))
    }

    @Test
    fun `a tenant administrator cannot take over an account that has rights elsewhere`() {
        val a = tenant(); val b = tenant()
        val actorEmail = "actor-${UUID.randomUUID()}@example.test"
        join(user(a, actorEmail), a, "Tenant Admin")
        val token = login(actorEmail, a)

        val own = user(a, "own-${UUID.randomUUID()}@example.test"); join(own, a, "Viewer")
        val shared = user(a, "shared-${UUID.randomUUID()}@example.test"); join(shared, a, "Viewer"); join(shared, b, "Tenant Admin")
        val platformAdmin = user(a, "platform-${UUID.randomUUID()}@example.test"); join(platformAdmin, a, "Viewer")
        QuarkusTransaction.requiringNew().run { em.find(User::class.java, UUID.fromString(platformAdmin)).isSuperadmin = true }

        val change = mapOf("password" to "Taken-over-12345")
        api(token).body(change).patch("$base/auth-users/$own?tenantId=$a").then().statusCode(200)
        api(token).body(change).patch("$base/auth-users/$shared?tenantId=$a").then().statusCode(403)
        api(token).body(change).patch("$base/auth-users/$platformAdmin?tenantId=$a").then().statusCode(403)
        api(token).body(mapOf("firstName" to "Renamed")).patch("$base/auth-users/$shared?tenantId=$a").then().statusCode(200)
    }

    @Test
    fun `nobody grants permissions they do not hold`() {
        val a = tenant()
        val email = "grants-${UUID.randomUUID()}@example.test"
        val id = user(a, email)
        val manager = api().body(mapOf("name" to "Members only", "abilities" to listOf("tenant:manage", "user:read", "module:read")))
            .post("$base/roles?tenantId=$a").then().statusCode(201).extract().jsonPath().getString("id")
        api().body(mapOf("authUserId" to id, "roleId" to manager)).post("$base/tenants/$a/memberships").then().statusCode(201)
        val other = user(a, "other-${UUID.randomUUID()}@example.test")
        val token = login(email, a)

        api(token).body(mapOf("name" to "Everything", "abilities" to listOf("*"))).post("$base/roles?tenantId=$a").then().statusCode(403)
        api(token).body(mapOf("abilities" to listOf("tenant:manage", "user:read", "module:read", "secret:manage"))).patch("$base/roles/$manager").then().statusCode(403)
        api(token).post("$base/roles/${role(a, "Tenant Admin")}/clone").then().statusCode(403)
        api(token).body(mapOf("authUserId" to other, "roleId" to role(a, "Tenant Admin"))).post("$base/tenants/$a/memberships").then().statusCode(403)
        api(token).body(mapOf("name" to "Readers", "abilities" to listOf("module:read"))).post("$base/roles?tenantId=$a").then().statusCode(201)
        api(token).get("$base/grafana/sync-states").then().statusCode(403)
    }
}
