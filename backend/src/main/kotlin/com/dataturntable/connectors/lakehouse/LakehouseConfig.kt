package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.Connector.Direction
import com.dataturntable.connectors.inbox.str
import java.net.URI

/** Connector types whose output is collected and written in batches (see [ConnectorBatchWriter]). */
val BATCH_TYPES = setOf(ConnectorType.S3, ConnectorType.ICEBERG, ConnectorType.JDBC)

/** One write to a lakehouse target. [id] is the same when the write is repeated. */
data class SinkBatch(val id: String, val createdAt: java.time.Instant, val records: List<Map<String, Any?>>)

/**
 * Writes a batch as a whole. Must be repeatable: writing a batch that is already there changes
 * nothing. Returns the records the target cannot take (index to reason); all others are written.
 * Throws when nothing was written and the batch should be tried again.
 */
fun interface BatchSink {
    fun write(batch: SinkBatch): Map<Int, String>
}

/** Checks the settings of the S3, ICEBERG and JDBC connectors when they are saved. */
object LakehouseConfig {
    val S3_FORMATS = setOf("parquet", "jsonl", "csv")
    val CATALOG_AUTH = setOf("none", "token", "oauth2", "sigv4")
    val TABLE_MODES = setOf("existing", "manage")

    /** A user-facing error, or null. Missing required fields are only reported for [complete] configurations. */
    fun validationError(type: ConnectorType, direction: Direction?, config: Map<String, Any?>): String? {
        // Iceberg replaces "env:NAME" values by environment variables of this process.
        config.entries.firstOrNull { (it.value as? String)?.trim()?.startsWith("env:") == true }
            ?.let { return "Field ${it.key} must not start with 'env:'" }
        return try {
            when (type) {
                ConnectorType.S3 -> {
                    config.str("endpoint")?.let(::httpUrl)
                    config.str("format")?.lowercase()?.let {
                        val allowed = if (direction == Direction.INPUT) S3_FORMATS + setOf("auto", "json", "text") else S3_FORMATS
                        require(it in allowed) { "format must be one of ${allowed.joinToString()}" }
                    }
                    if (config.str("prefix").orEmpty().split('/').any { it == ".." }) return "prefix must not contain '..'"
                }
                ConnectorType.ICEBERG -> {
                    config.str("catalogUri")?.let(::httpUrl)
                    config.str("oauthServerUri")?.let(::httpUrl)
                    config.str("s3Endpoint")?.let(::httpUrl)
                    config.str("auth")?.let { require(it in CATALOG_AUTH) { "auth must be one of ${CATALOG_AUTH.joinToString()}" } }
                    config.str("tableMode")?.let { require(it in TABLE_MODES) { "tableMode must be one of ${TABLE_MODES.joinToString()}" } }
                    config.str("table")?.let { require('.' in it) { "table must be written as namespace.table" } }
                }
                ConnectorType.JDBC -> {
                    config.str("engine")?.let { JdbcEngines.require(it) }
                    config.str("host")?.let { require(JdbcEngines.HOST.matches(it)) { "host must be a host name or address without protocol, port or path" } }
                    config.str("database")?.let { require(JdbcEngines.DATABASE.matches(it)) { "database contains characters that are not allowed" } }
                    if (direction == Direction.INPUT && config.str("cursorColumn") == null) return "cursorColumn is required for a SQL input: the platform reads rows with a higher value on every poll"
                }
                else -> Unit
            }
            null
        } catch (e: IllegalArgumentException) {
            e.message
        }
    }

    /** Hosts the connector talks to, for the destination policy. */
    fun hosts(type: ConnectorType, config: Map<String, Any?>): List<String> = when (type) {
        ConnectorType.S3 -> listOfNotNull(config.str("endpoint")?.let { httpUrl(it).host })
        ConnectorType.ICEBERG -> listOf("catalogUri", "oauthServerUri", "s3Endpoint").mapNotNull { k -> config.str(k)?.let { httpUrl(it).host } }
        ConnectorType.JDBC -> listOfNotNull(config.str("host"))
        else -> emptyList()
    }

    fun requiredFields(type: ConnectorType): List<String> = when (type) {
        ConnectorType.S3 -> listOf("bucket")
        ConnectorType.ICEBERG -> listOf("catalogUri", "table")
        ConnectorType.JDBC -> listOf("engine", "host", "table")
        else -> emptyList()
    }

    fun httpUrl(raw: String): URI {
        val uri = try { URI(raw) } catch (_: Exception) { throw IllegalArgumentException("'$raw' is not a valid URL") }
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "'$raw' must be an absolute http or https URL without credentials"
        }
        return uri
    }
}
