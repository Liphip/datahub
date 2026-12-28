package com.dataturntable.api

import com.dataturntable.test.TestAuthHelpers
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.UUID

/** AUD-01: changes to code, data, metadata and running connectors are on record, on the component they concern. */
@QuarkusTest
class ChangeAuditTest {
    private val base = "/api/internal/v1"
    private val token by lazy { TestAuthHelpers.createAdminToken() }
    private fun api() = given().header("Authorization", "Bearer $token").contentType(ContentType.JSON)

    private val tenant by lazy {
        val root = api().get("$base/tenants").then().statusCode(200).extract().jsonPath().getString("[0].id")
        api().body(mapOf("name" to "audited-${UUID.randomUUID()}", "parentId" to root)).post("$base/tenants").then().statusCode(201).extract().jsonPath().getString("id")
    }

    private fun actions(type: String, id: String): List<String> =
        api().get("$base/audit?tenantId=$tenant&resourceType=$type&resourceId=$id&limit=100").then().statusCode(200)
            .extract().jsonPath().getList<String>("items.action").reversed()

    @Test
    fun `module changes`() {
        val id = api().body(mapOf("name" to "Doubler", "moduleType" to "PROCESSING")).post("$base/modules?tenantId=$tenant").then().statusCode(201).extract().jsonPath().getString("id")
        fun version(code: String) = api().body(mapOf("code" to code)).post("$base/modules/$id/versions").then().statusCode(201).extract().jsonPath().getString("id")
        version("def process(d): return d")
        val second = version("def process(d): return SECRET_LOGIC")
        api().post("$base/modules/$id/versions/$second/default").then().statusCode(200)
        api().body(mapOf("versionTag" to "v2")).patch("$base/modules/$id/versions/$second").then().statusCode(200)
        api().body(mapOf("name" to "Renamed")).patch("$base/modules/$id").then().statusCode(200)
        val trail = api().get("$base/audit?tenantId=$tenant&resourceType=module&resourceId=$id").then().statusCode(200).extract().asString()
        assertFalse("SECRET_LOGIC" in trail, "code belongs in the version, not in the audit trail")
        api().delete("$base/modules/$id").then().statusCode(204)
        assertEquals(listOf("module.created", "module.version.created", "module.version.created", "module.version.default_changed",
            "module.version.updated", "module.updated", "module.deleted"), actions("module", id))
    }

    @Test
    fun `tables and inserted data`() {
        val table = "audited_${System.nanoTime()}"
        api().body(mapOf("tableName" to table)).post("/api/v1/data/$tenant/tables/register").then().statusCode(201)
        api().body(listOf(mapOf("time" to "2026-01-01T00:00:00Z", "device_id" to "d", "value" to 1))).post("/api/v1/data/$tenant/insert?table=$table").then().statusCode(200)
        api().delete("/api/v1/data/$tenant/tables/$table").then().statusCode(204)
        assertEquals(listOf("data.table.registered", "data.inserted", "data.table.deleted"), actions("data_table", table))
    }

    @Test
    fun `metadata changes`() {
        val key = "meter"
        val type = api().body(mapOf("typeKey" to key, "identifierSchemes" to listOf(mapOf("key" to "serial")))).post("$base/metadata/types?tenantId=$tenant")
            .then().statusCode(201).extract().jsonPath().getString("id")
        api().body(mapOf("name" to "Meter")).patch("$base/metadata/types/$type").then().statusCode(200)
        val upsert = mapOf("type" to key, "match" to mapOf("scheme" to "serial", "value" to "4711"), "name" to "M1")
        val id = api().body(upsert).post("$base/metadata/objects/upsert?tenantId=$tenant").then().statusCode(200).extract().jsonPath().getString("id")
        api().body(upsert).post("$base/metadata/objects/upsert?tenantId=$tenant").then().statusCode(200)
        api().delete("$base/metadata/objects/$id").then().statusCode(204)
        api().delete("$base/metadata/types/$type").then().statusCode(204)
        assertEquals(listOf("metadata.object.created", "metadata.object.deleted"), actions("metadata_object", id), "an upsert without a change leaves no record")
        assertEquals(listOf("metadata.type.created", "metadata.type.updated", "metadata.type.deleted"), actions("metadata_type", type))
    }

    @Test
    fun `starting, stopping and copying a connector`() {
        val id = api().body(mapOf("name" to "Hook", "connectorType" to "REST", "direction" to "OUTPUT", "config" to mapOf("url" to "http://127.0.0.1:9/")))
            .post("$base/connectors?tenantId=$tenant").then().log().ifValidationFails().statusCode(201).extract().jsonPath().getString("id")
        api().post("$base/connectors/$id/disconnect").then().statusCode(200)
        api().post("$base/connectors/$id/connect").then().statusCode(200)
        val copy = api().body(mapOf("name" to "Copy")).post("$base/connectors/$id/clone").then().statusCode(201).extract().jsonPath().getString("id")
        assertEquals(listOf("connector.disconnected", "connector.connected"), actions("connector", id).filter { "connected" in it })
        assertEquals(listOf("connector.cloned"), actions("connector", copy))
    }
}
