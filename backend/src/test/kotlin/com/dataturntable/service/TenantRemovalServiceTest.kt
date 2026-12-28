package com.dataturntable.service

import com.dataturntable.system.SystemStateStore
import com.dataturntable.test.PostgresTestProfile
import com.dataturntable.test.TestAuthHelpers
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** DAT-09, with the foreign keys and roles of PostgreSQL. */
@QuarkusTest
@TestProfile(PostgresTestProfile::class)
@EnabledIf("com.dataturntable.test.PostgresTestProfile#available")
class TenantRemovalServiceTest {
    @Inject lateinit var removal: TenantRemovalService
    @Inject lateinit var state: SystemStateStore
    @Inject lateinit var dataSource: DataSource

    private val api = "/api/internal/v1"
    private val admin by lazy { TestAuthHelpers.createAdminToken() }

    private fun request(token: String = admin): RequestSpecification = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)
    private fun create(path: String, body: Map<String, Any?>) = request().body(body).post("$api$path").then().statusCode(201).extract().jsonPath().getString("id")
    private fun tenant(parent: String) = create("/tenants", mapOf("name" to "r-${UUID.randomUUID()}", "parentId" to parent))
    private fun query(sql: String): String? = dataSource.connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { if (it.next()) it.getString(1) else null } } }
    private fun schema(tenant: String) = "tenant_${tenant.replace("-", "_")}"

    /** A user of [tenants] who has signed in, which is audited with their id. */
    private fun member(vararg tenants: String): Pair<String, String> {
        val email = "r-${UUID.randomUUID()}@example.org"
        val user = create("/auth-users?tenantId=${tenants.first()}", mapOf("email" to email, "password" to "Password-123!"))
        for (tenant in tenants) {
            val role = create("/roles?tenantId=$tenant", mapOf("name" to "r-${UUID.randomUUID()}", "abilities" to listOf("data:read")))
            create("/tenants/$tenant/memberships", mapOf("authUserId" to user, "roleId" to role))
        }
        given().contentType(ContentType.JSON).body(mapOf("email" to email, "password" to "Password-123!")).post("$api/auth/login").then().statusCode(200)
        return user to email
    }

    private fun insert(tenant: String) = request().body(listOf(mapOf("time" to "2026-01-01T00:00:00Z", "device_id" to "d", "value" to 1)))
        .post("/api/v1/data/$tenant/insert?table=measurements").then().statusCode(org.hamcrest.Matchers.lessThan(300))

    @Test
    fun `a tenant goes with its data and the accounts that only it had`() {
        val root = request().get("$api/tenants").then().extract().jsonPath().getString("[0].id")
        val tenant = tenant(root); val other = tenant(root)
        val (own, _) = member(tenant)
        val (shared, _) = member(tenant, other)
        insert(tenant); insert(other)
        val module = UUID.randomUUID(); val version = UUID.randomUUID(); val connector = UUID.randomUUID()
        dataSource.connection.use { c -> c.createStatement().use {
            it.execute("INSERT INTO code_modules (id, tenant_id, name, module_type, created_by) VALUES ('$module', '$tenant', 'm', 'PROCESSING', '$own')")
            it.execute("INSERT INTO module_versions (id, module_id, version, code, content_fingerprint, created_by) VALUES ('$version', '$module', '1', 'x', 'f', '$own')")
            it.execute("INSERT INTO executions (id, tenant_id, module_version_id, status, backend, runtime_image) VALUES ('${UUID.randomUUID()}', '$tenant', '$version', 'SUCCEEDED', 'docker', 'i')")
            it.execute("INSERT INTO connectors (id, tenant_id, name, connector_type, direction, created_by) VALUES ('$connector', '$tenant', 'c', 'REST', 'OUTPUT', '$own')")
            it.execute("INSERT INTO connector_revisions (id, connector_id, revision, snapshot, created_by) VALUES ('${UUID.randomUUID()}', '$connector', 1, '{}', '$own')")
            it.execute("INSERT INTO audit_notes (id, tenant_id, resource_type, resource_id, author_id, note) VALUES ('${UUID.randomUUID()}', '$tenant', 'connector', '$connector', '$own', 'n')")
        } }

        val child = tenant(tenant)
        request().delete("$api/tenants/$tenant").then().statusCode(409)
        request().delete("$api/tenants/$child").then().statusCode(204)
        request().delete("$api/tenants/$tenant").then().statusCode(204)

        for (table in listOf("tenants WHERE id", "memberships WHERE tenant_id", "code_modules WHERE tenant_id", "executions WHERE tenant_id", "connectors WHERE tenant_id")) {
            assertEquals("0", query("SELECT count(*) FROM $table = '$tenant'"), table)
        }
        assertNull(query("SELECT 1 FROM users WHERE id = '$own'"))
        assertEquals("1", query("SELECT 1 FROM users WHERE id = '$shared'"))
        assertEquals("1", query("SELECT count(*) FROM audit_events WHERE tenant_id = '$tenant' AND action = 'identity.tenant.deleted'"))
        request().get("$api/audit/verify").then().statusCode(200).body("intact", org.hamcrest.Matchers.equalTo(true))

        // The data follows once messages under way are finished.
        val now = Instant.now()
        removal.removeDue(now)
        assertEquals("1", query("SELECT count(*) FROM ${schema(tenant)}.measurements"))
        state.update(TenantRemovalService.KEY) { it + (other to now.toString()) }
        removal.removeDue(now.plus(TenantRemovalService.GRACE).plusSeconds(5))
        assertNull(query("SELECT 1 FROM pg_namespace WHERE nspname = '${schema(tenant)}'"))
        assertNull(query("SELECT 1 FROM pg_roles WHERE rolname = '${schema(tenant)}'"))
        assertEquals("1", query("SELECT count(*) FROM ${schema(other)}.measurements"), "a tenant that exists keeps its data")
        assertEquals(emptyMap<String, Any?>(), state.read(TenantRemovalService.KEY))
    }

    @Test
    fun `an account can be removed although the audit trail names it`() {
        val root = request().get("$api/tenants").then().extract().jsonPath().getString("[0].id")
        val tenant = tenant(root)
        val (user, email) = member(tenant)
        request().delete("$api/auth-users/$user?tenantId=$tenant").then().statusCode(204)
        assertNull(query("SELECT 1 FROM users WHERE id = '$user'"))
        assertEquals(email, query("SELECT actor_name FROM audit_events WHERE actor_id = '$user' LIMIT 1"))
    }
}
