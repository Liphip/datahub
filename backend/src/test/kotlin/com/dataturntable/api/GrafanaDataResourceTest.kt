package com.dataturntable.api

import com.dataturntable.grafana.GrafanaDataToken
import com.dataturntable.test.PostgresTestProfile
import com.dataturntable.test.TestAuthHelpers
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.hasItems
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/** INT-01: dashboards show what the signed-in user may read, and nothing else. */
@QuarkusTest
@TestProfile(PostgresTestProfile::class)
@EnabledIf("com.dataturntable.test.PostgresTestProfile#available")
class GrafanaDataResourceTest {
    @Inject lateinit var tokens: GrafanaDataToken

    private val api = "/api/internal/v1"
    private val admin by lazy { TestAuthHelpers.createAdminToken() }
    private val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()

    private fun request(token: String = admin): RequestSpecification = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)

    private fun tenant(): UUID {
        val root = request().get("$api/tenants").then().extract().jsonPath().getString("[0].id")
        return UUID.fromString(request().body(mapOf("name" to "g-${UUID.randomUUID()}", "parentId" to root)).post("$api/tenants").then().statusCode(201).extract().jsonPath().getString("id"))
    }

    /** Returns the e-mail address and the id of the membership. */
    private fun member(tenant: UUID, vararg abilities: String): Pair<String, String> {
        val email = "g-${UUID.randomUUID()}@example.org"
        val role = request().body(mapOf("name" to "g-${UUID.randomUUID()}", "abilities" to abilities.toList())).post("$api/roles?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        val user = request().body(mapOf("email" to email, "password" to "Password-123!")).post("$api/auth-users?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        return email to request().body(mapOf("authUserId" to user, "roleId" to role)).post("$api/tenants/$tenant/memberships").then().statusCode(201).extract().jsonPath().getString("id")
    }

    /** As Grafana's server sends it. */
    private fun grafana(tenant: UUID, user: String?, token: String = tokens.of(tenant)): RequestSpecification =
        given().contentType(ContentType.JSON).header(GrafanaDataResource.TOKEN, token).also { if (user != null) it.header(GrafanaDataResource.USER, user) }

    private fun table(tenant: UUID) {
        val config = ConfigProvider.getConfig()
        fun value(name: String) = config.getValue("quarkus.datasource.$name", String::class.java)
        val schema = "tenant_${tenant.toString().replace("-", "_")}"
        DriverManager.getConnection(value("jdbc.url"), value("username"), value("password")).use { c ->
            c.createStatement().use {
                it.execute("CREATE SCHEMA IF NOT EXISTS $schema")
                it.execute("CREATE TABLE $schema.meters (time timestamptz, device_id text, value double precision, tags jsonb)")
                it.execute("""INSERT INTO $schema.meters SELECT to_timestamp(${start / 1000} + n * 10), 'm' || n % 2, n, jsonb_build_object('room', 'r' || n % 2, 'temp', '2' || n % 2) FROM generate_series(0, 11) n""")
            }
        }
    }

    private fun path(tenant: UUID, rest: String) = "/api/grafana/v1/$tenant/$rest"

    @Test
    fun `only the data source of the tenant and people who may read its data get an answer`() {
        val tenant = tenant(); val other = tenant()
        table(tenant)
        val (reader, membership) = member(tenant, "data:read")
        val (writer, _) = member(tenant, "pipeline:read")
        val (stranger, _) = member(other, "data:read")
        grafana(tenant, reader).get(path(tenant, "tables")).then().statusCode(200).body("", equalTo(listOf("meters")))
        grafana(tenant, reader.uppercase()).get(path(tenant, "tables")).then().statusCode(200)
        grafana(tenant, writer).get(path(tenant, "tables")).then().statusCode(403)
        grafana(tenant, stranger).get(path(tenant, "tables")).then().statusCode(403)
        grafana(tenant, "admin").get(path(tenant, "tables")).then().statusCode(403)
        grafana(tenant, null).get(path(tenant, "tables")).then().statusCode(403)
        grafana(tenant, reader, tokens.of(other)).get(path(tenant, "tables")).then().statusCode(401)
        given().header(GrafanaDataResource.USER, reader).get(path(tenant, "tables")).then().statusCode(401)
        // A revoked membership counts at once, whatever Grafana still knows.
        request().delete("$api/tenants/$tenant/memberships/$membership").then().statusCode(204)
        grafana(tenant, reader).get(path(tenant, "tables")).then().statusCode(403)
    }

    @Test
    fun `records written through the data API are found`() {
        val tenant = tenant()
        request().body(listOf(mapOf("time" to "2026-01-01T00:00:00Z", "device_id" to "a", "value" to 1.5, "tags" to mapOf("room" to "x")))).post("/api/v1/data/$tenant/insert?table=measurements").then().statusCode(200)
        grafana(tenant, member(tenant, "data:read").first).body(mapOf("table" to "measurements", "fields" to listOf("value", "tags.room"))).post(path(tenant, "query"))
            .then().statusCode(200).body("rows", equalTo(listOf(listOf(start, 1.5f, "x"))))
    }

    @Test
    fun `rows, series and values are read, names are checked`() {
        val tenant = tenant(); table(tenant)
        val user = member(tenant, "data:read").first
        fun query(vararg fields: Pair<String, Any?>) = grafana(tenant, user).body(mapOf("table" to "meters", "from" to start, "to" to start + 3_600_000, *fields)).post(path(tenant, "query")).then()

        grafana(tenant, user).get(path(tenant, "tables/meters/columns")).then().statusCode(200).body("name", hasItems("time", "value", "tags", "tags.room")).body("find { it.name == 'value' }.type", equalTo("number"))
        grafana(tenant, user).get(path(tenant, "tables/meters/values/tags.room")).then().statusCode(200).body("", equalTo(listOf("r0", "r1")))

        query().statusCode(200).body("rows.size()", equalTo(12)).body("columns[0].name", equalTo("time")).body("rows[0][0]", equalTo(start)).body("truncated", equalTo(false))
        query("from" to start + 60_000).statusCode(200).body("rows.size()", equalTo(6))
        query("aggregate" to "avg", "fields" to listOf("value"), "intervalMs" to 60_000).statusCode(200).body("rows", equalTo(listOf(listOf(start, 2.5f), listOf(start + 60_000, 8.5f))))
        query("aggregate" to "max", "fields" to listOf("value", "tags.temp"), "labels" to listOf("tags.room"), "intervalMs" to 3_600_000, "filters" to listOf(mapOf("field" to "device_id", "values" to listOf("m1"))))
            .statusCode(200).body("rows", equalTo(listOf(listOf(start, "r1", 11.0f, 21.0f)))).body("columns[1].label", equalTo(true))
        query("aggregate" to "count", "fields" to listOf("device_id"), "intervalMs" to 3_600_000).statusCode(200).body("rows[0][1]", equalTo(12))

        query("table" to "meters\"; DROP TABLE x").statusCode(400)
        query("table" to "nothing").statusCode(404)
        query("fields" to listOf("value\" FROM pg_roles --")).statusCode(400)
        query("fields" to listOf("tags.x' || current_user || '")).statusCode(400)
        query("aggregate" to "pg_sleep", "fields" to listOf("value")).statusCode(400)
        query("aggregate" to "avg", "fields" to listOf("device_id")).statusCode(400)
    }
}
