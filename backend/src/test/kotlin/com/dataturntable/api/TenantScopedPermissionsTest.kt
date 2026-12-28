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

    private fun member(tenant: String, abilities: List<String>): Pair<String, String> {
        val email = "member-${UUID.randomUUID()}@example.test"
        val id = user(tenant, email)
        val role = api().body(mapOf("name" to "r-${UUID.randomUUID()}", "abilities" to abilities)).post("$base/roles?tenantId=$tenant")
            .then().statusCode(201).extract().jsonPath().getString("id")
        api().body(mapOf("authUserId" to id, "roleId" to role)).post("$base/tenants/$tenant/memberships").then().statusCode(201)
        return id to login(email, tenant)
    }

    @Test
    fun `who manages users cannot sign in as somebody with more permissions`() {
        val a = tenant()
        val (_, helpdesk) = member(a, listOf("user:read", "user:write"))
        val boss = user(a, "boss-${UUID.randomUUID()}@example.test"); join(boss, a, "Tenant Admin")
        val (peer, _) = member(a, listOf("user:read"))
        val change = mapOf("password" to "Taken-over-12345")
        api(helpdesk).body(change).patch("$base/auth-users/$boss?tenantId=$a").then().statusCode(403)
        api(helpdesk).body(change).patch("$base/auth-users/$peer?tenantId=$a").then().statusCode(200)
    }

    @Test
    fun `a temporary administrator cannot extend rights`() {
        val a = tenant()
        val (id, token) = member(a, listOf("tenant:manage", "user:read"))
        val boss = user(a, "boss-${UUID.randomUUID()}@example.test"); join(boss, a, "Tenant Admin")
        val memberships = api().get("$base/tenants/$a/memberships").then().statusCode(200).extract().jsonPath()
        fun membership(user: String) = memberships.getString("find { it.authUserId == '$user' }.id")
        val period = mapOf("validUntil" to "2099-01-01T00:00:00Z")
        api(token).body(period).patch("$base/tenants/$a/memberships/${membership(id)}").then().statusCode(403)
        api(token).body(period).patch("$base/tenants/$a/memberships/${membership(boss)}").then().statusCode(403)

        val admins = role(a, "Tenant Admin")
        api().body(mapOf("isDisabled" to true)).patch("$base/roles/$admins").then().statusCode(200)
        api(token).body(mapOf("isDisabled" to false)).patch("$base/roles/$admins").then().statusCode(403)
    }

    @Test
    fun `platform administrators cannot be removed by a tenant`() {
        val a = tenant()
        val (_, token) = member(a, listOf("user:read", "user:delete", "tenant:manage"))
        val platformAdmin = user(a, "platform-${UUID.randomUUID()}@example.test"); join(platformAdmin, a, "Viewer")
        QuarkusTransaction.requiringNew().run { em.find(User::class.java, UUID.fromString(platformAdmin)).isSuperadmin = true }
        api(token).delete("$base/auth-users/$platformAdmin?tenantId=$a").then().statusCode(403)
        api().delete("$base/auth-users/$platformAdmin?tenantId=$a").then().statusCode(204)
        QuarkusTransaction.requiringNew().run { org.junit.jupiter.api.Assertions.assertNotNull(em.find(User::class.java, UUID.fromString(platformAdmin))) }
    }

    @Test
    fun `a sub-tenant gets the limits of the tenant that creates it`() {
        val a = tenant()
        api().body(mapOf("quota" to "{\"maxPipelines\":1}")).patch("$base/tenants/$a").then().statusCode(200)
        val (_, token) = member(a, listOf("tenant:manage", "pipeline:write"))
        val child = api(token).body(mapOf("name" to "child-${UUID.randomUUID()}", "parentId" to a)).post("$base/tenants").then().statusCode(201).extract().jsonPath().getString("id")
        api(token).body(mapOf("name" to "one")).post("$base/pipelines?tenantId=$child").then().statusCode(201)
        api(token).body(mapOf("name" to "two")).post("$base/pipelines?tenantId=$child").then().statusCode(409)
    }

    @Test
    fun `reading runs and connector states needs the permission`() {
        val a = tenant()
        val (_, token) = member(a, listOf("user:read"))
        api(token).get("$base/connectors/statuses?tenantId=$a").then().statusCode(403)
        api(token).get("$base/pipelines/runs/summary/all").then().statusCode(200).body(not(org.hamcrest.CoreMatchers.containsString(a)))
    }

    @Test
    fun `users change their own password, which ends the other sessions`() {
        val a = tenant()
        val email = "own-${UUID.randomUUID()}@example.test"
        join(user(a, email), a, "Viewer")
        val old = login(email, a)
        fun change(current: String, new: String) = api(old).body(mapOf("currentPassword" to current, "newPassword" to new)).post("$base/auth/password").then()
        change("wrong", "Another-pass-1").statusCode(403)
        change(password, "short").statusCode(400)
        val token = change(password, "Another-pass-1").statusCode(200).extract().jsonPath().getString("token")
        api(token).get("$base/auth/me").then().statusCode(200)
        api(old).get("$base/auth/me").then().statusCode(401)
    }
}
