package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.Connector.ConnectorType.ICEBERG
import com.dataturntable.connectors.Connector.ConnectorType.JDBC
import com.dataturntable.connectors.Connector.ConnectorType.S3
import com.dataturntable.connectors.Connector.Direction.INPUT
import com.dataturntable.connectors.Connector.Direction.OUTPUT
import com.dataturntable.connectors.DestinationPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.Optional

class LakehouseConfigTest {
    private val strict = DestinationPolicy(Optional.empty())

    @Test
    fun `valid settings pass`() {
        assertNull(LakehouseConfig.validationError(S3, OUTPUT, mapOf("endpoint" to "https://s3.example.com", "bucket" to "b", "format" to "parquet")))
        assertNull(LakehouseConfig.validationError(ICEBERG, OUTPUT, mapOf("catalogUri" to "https://c.example.com/api", "table" to "ns.t", "auth" to "oauth2")))
        assertNull(LakehouseConfig.validationError(JDBC, INPUT, mapOf("engine" to "trino", "host" to "trino.example.com", "database" to "hive/default", "table" to "t", "cursorColumn" to "id")))
    }

    @Test
    fun `settings that would reach into this installation are refused`() {
        assertNotNull(LakehouseConfig.validationError(ICEBERG, OUTPUT, mapOf("warehouse" to "env:DB_PASSWORD")))
        assertNotNull(LakehouseConfig.validationError(ICEBERG, OUTPUT, mapOf("catalogUri" to "file:///etc/passwd")))
        assertNotNull(LakehouseConfig.validationError(JDBC, OUTPUT, mapOf("host" to "db/x?socketFactory=evil")))
        assertNotNull(LakehouseConfig.validationError(JDBC, OUTPUT, mapOf("host" to "db", "database" to "x?loggerFile=/tmp/a")))
        assertNotNull(LakehouseConfig.validationError(JDBC, OUTPUT, mapOf("engine" to "h2")))
        assertNotNull(LakehouseConfig.validationError(JDBC, INPUT, mapOf("engine" to "trino")))
    }

    @Test
    fun `internal destinations are refused before connecting`() {
        assertThrows(DestinationPolicy.ProhibitedDestinationException::class.java) { S3Access.client(mapOf("endpoint" to "http://169.254.169.254", "accessKeyId" to "a", "secretAccessKey" to "b"), strict) }
        assertThrows(DestinationPolicy.ProhibitedDestinationException::class.java) { IcebergAccess(mapOf("catalogUri" to "http://127.0.0.1:1", "table" to "a.b"), strict) }
        assertThrows(DestinationPolicy.ProhibitedDestinationException::class.java) { JdbcEngines.connect(mapOf("engine" to "postgresql", "host" to "127.0.0.1"), strict, Path.of("none")) }
    }

    @Test
    fun `a missing driver names the directory`() {
        val e = assertThrows(IllegalStateException::class.java) { JdbcEngines.connect(mapOf("engine" to "snowflake", "host" to "192.0.2.1"), strict, Path.of("target/none")) }
        assertTrue("target/none" in e.message!!)
    }

    @Test
    fun `numbers become double, mixed fields text, and empty fields no column`() {
        val columns = RecordTypes.inferColumns(listOf(mapOf("a" to 1, "b" to true, "c" to null, "d" to 1), mapOf("a" to 2.5, "d" to "x", "e" to listOf(1))), null)
        assertEquals(mapOf("a" to "double", "b" to "boolean", "d" to "string", "e" to "string"), columns.mapValues { it.value.toString() })
    }
}
