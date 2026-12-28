package com.dataturntable.connectors

import com.dataturntable.connectors.Connector.ConnectorType.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConnectionScopeTest {
    private fun allowed(type: Connector.ConnectorType, prefix: String, vararg config: Pair<String, Any?>) =
        assertNull(ConnectionScope.violation(type, prefix, mapOf(*config)), config.joinToString())

    private fun refused(type: Connector.ConnectorType, prefix: String, vararg config: Pair<String, Any?>) =
        assertNotNull(ConnectionScope.violation(type, prefix, mapOf(*config)), config.joinToString())

    @Test
    fun `topics stay below the prefix`() {
        listOf("acme/heat", "acme/heat/1", "acme/heat/#", "acme/heat/+/temp").forEach { assertTrue(ConnectionScope.topicAllowed("acme/heat", it), it) }
        listOf("#", "+/heat/1", "acme/#", "acme/heating", "acme/+/1", "\$SYS/#", "/acme/heat/1", "acme/heat/").forEach { assertFalse(ConnectionScope.topicAllowed("acme/heat", it), it) }
        assertTrue(ConnectionScope.topicAllowed(null, "#"))
    }

    @Test
    fun `paths cannot leave the prefix`() {
        listOf("v1/meters", "/v1/meters", "/v1/meters/7", "/v1/meters?since=1").forEach { allowed(REST, "v1/meters", "path" to it) }
        listOf(null, "", "/", "/v1", "/v1/metersx", "/v1/meters/../users", "/v1/meters/%2e%2e/users", "/v1/meters/..%2fusers", "/v1/meters%252f..", "/v1//meters", "/v1/meters\\..\\users")
            .forEach { refused(REST, "v1/meters", "path" to it) }
        allowed(SFTP, "in", "path" to "/in/a", "processedDir" to "done")
        refused(SFTP, "in", "path" to "/in/a", "processedDir" to "/out")
        refused(SFTP, "in", "path" to "/in/a", "processedDir" to "../../out")
        refused(S3, "tenant-a", "prefix" to "tenant-ab/x")
        refused(S3, "tenant-a")
        allowed(S3, "tenant-a", "prefix" to "tenant-a/x/")
    }

    @Test
    fun `tables and mail folders`() {
        allowed(ICEBERG, "acme", "table" to "acme.readings")
        refused(ICEBERG, "acme", "table" to "acme2.readings")
        refused(JDBC, "acme")
        allowed(EMAIL, "INBOX", "afterRead" to "keep")
        refused(EMAIL, "INBOX", "afterRead" to "move")
        refused(EMAIL, "Meters")
    }

    @Test
    fun `prefixes are stored in one form`() {
        assertEquals("acme/heat", ConnectionScope.normalizePrefix(MQTT, " /acme/heat/ "))
        assertNull(ConnectionScope.normalizePrefix(REST, "/"))
        listOf("a/#", "+/b", "a//b", "a/../b").forEach { raw -> assertThrows(IllegalArgumentException::class.java, { ConnectionScope.normalizePrefix(MQTT, raw) }, raw) }
    }

    /** Whoever sets these decides where the credentials of the connection are sent. */
    @Test
    fun `tenants set no endpoint, credential or transport security`() {
        ConnectionScope.TYPES.forEach { type ->
            val own = ConnectionScope.tenantFields(type)
            assertTrue(own.none(ConnectorSecretReferences::isCredential), "$type")
            val fixed = setOf("broker", "baseUrl", "url", "host", "port", "tls", "endpoint", "bucket", "catalogUri", "oauthServerUri", "s3Endpoint", "warehouse",
                "username", "accessKeyId", "auth", "hostKeyFingerprint", "headers", "apiKeyHeader", "secretRefs", "brokerCredentialId", "engine", "database")
            assertTrue(own.intersect(fixed).isEmpty(), "$type: ${own.intersect(fixed)}")
        }
    }
}
