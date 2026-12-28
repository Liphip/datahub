package com.dataturntable.service

import com.dataturntable.module.ModuleType
import com.dataturntable.module.ModuleVersion
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.postgresql.util.PGobject
import java.sql.Clob
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.Optional

/**
 * Defines the class `PipelineDataExecutionOutput`, the contract implemented by this source unit.
 */
data class PipelineDataExecutionOutput(
    val result: Any?,
    val stdout: String,
    val stderr: String = "",
    val durationMs: Long,
)

@ApplicationScoped
/**
 * Defines the class `PipelineDataService`, the contract implemented by this source unit.
 */
class PipelineDataService(
    @ConfigProperty(name = "dataturntable.pipeline-data.jdbc.url", defaultValue = "")
    private val configuredJdbcUrl: Optional<String>,
    @ConfigProperty(name = "dataturntable.pipeline-data.jdbc.username", defaultValue = "")
    private val configuredUsername: Optional<String>,
    @ConfigProperty(name = "dataturntable.pipeline-data.jdbc.password", defaultValue = "")
    private val configuredPassword: Optional<String>,
    @ConfigProperty(name = "quarkus.datasource.jdbc.url")
    private val defaultJdbcUrl: String,
    @ConfigProperty(name = "quarkus.datasource.username", defaultValue = "")
    private val defaultUsername: String,
    @ConfigProperty(name = "quarkus.datasource.password", defaultValue = "")
    private val defaultPassword: String,
    private val tenantDatabaseRoleService: TenantDatabaseRoleService,
) {
    private val objectMapper = com.dataturntable.json.JsonObjectMappers.create()
    private val identifierRegex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /**
     * Processes the named request, event, or operation.
     */
    fun execute(
        moduleVersion: ModuleVersion,
        moduleType: ModuleType,
        inputData: Any?,
        tenantId: UUID,
        /** Identifies this execution (run and node); makes appends idempotent. */
        recordKeyPrefix: String? = null,
    ): PipelineDataExecutionOutput {
        val startedAt = System.currentTimeMillis()
        val config = parseConfig(moduleVersion.config)
        val schema = resolveSchema(config, tenantId)
        val table = requireIdentifier(config["table"]?.toString(), "table")

        return connection().use { connection ->
            connection.autoCommit = false
            // NFR-S8: on PostgreSQL, isolate by database role, not only by the schema name this
            // method computed — a module config naming another tenant's schema is then refused by
            // PostgreSQL's own grants. No-op on H2 (tests) and a logged fallback if the connecting
            // user lacks CREATEROLE (see TenantDatabaseRoleService).
            val postgres = !isH2(connection)
            if (postgres) tenantDatabaseRoleService.ensureRoleAndSchema(connection, tenantId, schema)
            val result = tenantDatabaseRoleService.withTenantRole(connection, tenantId) {
                ensureSchemaExists(connection, schema)
                when (moduleType) {
                    ModuleType.DB_LOAD -> executeLoad(connection, schema, table, config, inputData)
                    ModuleType.DB_SAVE -> executeSave(connection, schema, table, config, inputData, recordKeyPrefix)
                    else -> throw IllegalArgumentException("Unsupported pipeline data module type: $moduleType")
                }
            }
            connection.commit()

            val durationMs = System.currentTimeMillis() - startedAt
            PipelineDataExecutionOutput(
                result = result,
                stdout = objectMapper.writeValueAsString(
                    mapOf(
                        "schema" to schema,
                        "table" to table,
                        "operation" to moduleType.name.lowercase(),
                        "durationMs" to durationMs,
                    )
                ),
                durationMs = durationMs
            )
        }
    }

    /**
     * Read query of a running module (`query_fn`, MOD-07): the keys of a DB_LOAD configuration,
     * always in the schema of [tenantId].
     */
    fun query(tenantId: UUID, query: Map<String, Any?>): List<Map<String, Any?>> {
        val unknown = query.keys - QUERY_KEYS
        require(unknown.isEmpty()) { "Unknown query key(s) ${unknown.sorted()}; allowed: ${QUERY_KEYS.sorted()}" }
        val schema = resolveSchema(emptyMap(), tenantId)
        val table = requireIdentifier(query["table"]?.toString(), "table")
        return connection().use { connection ->
            connection.autoCommit = false
            if (!isH2(connection)) tenantDatabaseRoleService.ensureRoleAndSchema(connection, tenantId, schema)
            val rows = tenantDatabaseRoleService.withTenantRole(connection, tenantId) {
                ensureSchemaExists(connection, schema)
                executeLoad(connection, schema, table, query, query)
            }
            connection.commit()
            rows
        }
    }

    /**
     * Processes the named request, event, or operation.
     */
    private fun executeLoad(
        connection: Connection,
        schema: String,
        table: String,
        config: Map<String, Any?>,
        inputData: Any?,
    ): List<Map<String, Any?>> {
        val selectedColumns = ((config["columns"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList())
            .map { requireIdentifier(it, "column") }
        val selectClause = if (selectedColumns.isEmpty()) "*" else selectedColumns.joinToString(", ") { quoteIdentifier(it) }

        val queryInput = asMap(inputData)
        val limit = ((queryInput["limit"] ?: config["limit"]) as? Number)?.toInt()?.coerceIn(1, 10_000) ?: 1000
        val orderBy = requireIdentifier((queryInput["orderBy"] ?: config["orderBy"])?.toString() ?: "created_at", "orderBy", allowFallback = true)
        val orderDirection = ((queryInput["orderDirection"] ?: config["orderDirection"])?.toString()?.uppercase() ?: "DESC")
            .let { if (it == "ASC") "ASC" else "DESC" }

        val filters = mutableListOf<String>()
        val values = mutableListOf<Any?>()

        val whereMap = asMap(queryInput["filters"])
        whereMap.forEach { (key, value) ->
            val column = quoteIdentifier(requireIdentifier(key, "filter"))
            when {
                value == null -> filters += "$column IS NULL"
                // {"ts": {"gte": "2026-01-01T00:00:00Z", "lt": ...}}
                value is Map<*, *> -> value.forEach { (operator, bound) ->
                    val sqlOperator = RANGE_OPERATORS[operator] ?: throw IllegalArgumentException("Unknown filter operator '$operator'; allowed: ${RANGE_OPERATORS.keys}")
                    filters += "$column $sqlOperator ?"
                    values += normalizeValue(bound)
                }
                else -> { filters += "$column = ?"; values += normalizeValue(value) }
            }
        }

        val sql = buildString {
            append("SELECT $selectClause FROM ${quoteIdentifier(schema)}.${quoteIdentifier(table)}")
            if (filters.isNotEmpty()) {
                append(" WHERE ")
                append(filters.joinToString(" AND "))
            }
            append(" ORDER BY ${quoteIdentifier(orderBy)} $orderDirection")
            append(" LIMIT ?")
        }

        connection.prepareStatement(sql).use { statement ->
            var index = 1
            val h2 = isH2(connection)
            values.forEach { bindValue(statement, index++, it, h2) }
            statement.setInt(index, limit)
            statement.queryTimeout = QUERY_TIMEOUT_SECONDS
            statement.executeQuery().use { rs ->
                val meta = rs.metaData
                val rows = mutableListOf<Map<String, Any?>>()
                while (rs.next()) {
                    val row = linkedMapOf<String, Any?>()
                    for (i in 1..meta.columnCount) {
                        row[meta.getColumnLabel(i)] = plainValue(rs.getObject(i))
                    }
                    rows += row
                }
                return rows
            }
        }
    }

    /**
     * Processes the named request, event, or operation.
     */
    private fun executeSave(
        connection: Connection,
        schema: String,
        table: String,
        config: Map<String, Any?>,
        inputData: Any?,
        recordKeyPrefix: String? = null,
    ): Map<String, Any?> {
        val rows = normalizeRows(inputData)
        if (rows.isEmpty()) {
            return mapOf("written" to 0, "schema" to schema, "table" to table)
        }

        ensureTableExists(connection, schema, table, rows.first(), config)

        val mode = (config["mode"]?.toString()?.lowercase() ?: "append")
        // Append mode: every row carries the key of the run, node and row position, so a run
        // executed again after a failover does not write its rows twice (upsert mode is
        // idempotent through its key columns already).
        val keyed = mode != "upsert" && recordKeyPrefix != null
        if (keyed) ensureRecordKey(connection, schema, table)
        val dataColumns = rows.flatMap { it.keys }.distinct().map { requireIdentifier(it, "column") }
        val columns = if (keyed) dataColumns + RECORD_KEY_COLUMN else dataColumns
        val placeholders = columns.joinToString(", ") { "?" }
        val columnSql = columns.joinToString(", ") { quoteIdentifier(it) }

        val sql = if (mode == "upsert") {
            val keyColumns = ((config["keyColumns"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList())
                .map { requireIdentifier(it, "keyColumns") }
            require(keyColumns.isNotEmpty()) { "DB_SAVE upsert mode requires keyColumns" }
            ensureUniqueKey(connection, schema, table, keyColumns)
            if (isH2(connection)) {
                // H2 has no ON CONFLICT extension; MERGE INTO ... KEY (...) VALUES (...) is its
                // upsert equivalent, matching the column order used for positional binding below.
                "MERGE INTO ${quoteIdentifier(schema)}.${quoteIdentifier(table)} ($columnSql) KEY (${keyColumns.joinToString(", ") { quoteIdentifier(it) }}) VALUES ($placeholders)"
            } else {
                val updateColumns = columns.filterNot { it in keyColumns }
                val updateSql = updateColumns.joinToString(", ") { "${quoteIdentifier(it)} = EXCLUDED.${quoteIdentifier(it)}" }
                "INSERT INTO ${quoteIdentifier(schema)}.${quoteIdentifier(table)} ($columnSql) VALUES ($placeholders) ON CONFLICT (${keyColumns.joinToString(", ") { quoteIdentifier(it) }}) DO UPDATE SET $updateSql"
            }
        } else if (keyed) {
            "INSERT INTO ${quoteIdentifier(schema)}.${quoteIdentifier(table)} ($columnSql) VALUES ($placeholders) ON CONFLICT (${quoteIdentifier(RECORD_KEY_COLUMN)}) DO NOTHING"
        } else {
            "INSERT INTO ${quoteIdentifier(schema)}.${quoteIdentifier(table)} ($columnSql) VALUES ($placeholders)"
        }

        val h2 = isH2(connection)
        connection.prepareStatement(sql).use { statement ->
            rows.forEachIndexed { rowIndex, row ->
                columns.forEachIndexed { idx, column ->
                    val value = if (column == RECORD_KEY_COLUMN && keyed) "$recordKeyPrefix:$rowIndex" else normalizeValue(row[column])
                    bindValue(statement, idx + 1, value, h2)
                }
                statement.addBatch()
            }
            val written = statement.executeBatch().sum()
            return mapOf("written" to written, "schema" to schema, "table" to table, "rows" to rows.size)
        }
    }

    /** PostgreSQL finds the row to update through a unique index on exactly the key columns. */
    private fun ensureUniqueKey(connection: Connection, schema: String, table: String, keyColumns: List<String>) {
        // Index names are limited to 63 characters, table and column names together may be longer.
        val name = "dt_key_" + UUID.nameUUIDFromBytes("$table|${keyColumns.joinToString("|")}".toByteArray()).toString().replace("-", "")
        connection.createStatement().use {
            it.execute("CREATE UNIQUE INDEX IF NOT EXISTS ${quoteIdentifier(name)} ON ${quoteIdentifier(schema)}.${quoteIdentifier(table)} (${keyColumns.joinToString(", ") { c -> quoteIdentifier(c) }})")
        }
    }

    private fun ensureRecordKey(connection: Connection, schema: String, table: String) {
        val qualified = "${quoteIdentifier(schema)}.${quoteIdentifier(table)}"
        connection.createStatement().use { stmt ->
            stmt.execute("ALTER TABLE $qualified ADD COLUMN IF NOT EXISTS ${quoteIdentifier(RECORD_KEY_COLUMN)} TEXT")
            stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS ${quoteIdentifier("${table}_dt_record_key")} ON $qualified (${quoteIdentifier(RECORD_KEY_COLUMN)})")
        }
    }

    /**
     * Implements `ensureSchemaExists` for this source unit.
     */
    private fun ensureSchemaExists(connection: Connection, schema: String) {
        // A restricted PostgreSQL tenant role cannot repeat CREATE SCHEMA, even with IF NOT EXISTS.
        connection.prepareStatement("SELECT 1 FROM information_schema.schemata WHERE schema_name = ?").use { query ->
            query.setString(1, schema)
            query.executeQuery().use { if (it.next()) return }
        }
        connection.createStatement().use { stmt ->
            stmt.execute("""CREATE SCHEMA IF NOT EXISTS ${quoteIdentifier(schema)}""")
        }
    }

    /**
     * Implements `ensureTableExists` for this source unit.
     */
    private fun ensureTableExists(
        connection: Connection,
        schema: String,
        table: String,
        sampleRow: Map<String, Any?>,
        config: Map<String, Any?>,
    ) {
        val h2 = isH2(connection)
        val explicitColumns = asMap(config["columnModel"])
        val columns = if (explicitColumns.isNotEmpty()) {
            explicitColumns.mapValues { (_, value) -> mapExplicitType(value?.toString(), h2) }
        } else {
            sampleRow.mapValues { (_, value) -> inferSqlType(value, h2) }
        }
        val timestampType = if (h2) "TIMESTAMP WITH TIME ZONE" else "TIMESTAMPTZ"
        val ddl = buildString {
            append("CREATE TABLE IF NOT EXISTS ${quoteIdentifier(schema)}.${quoteIdentifier(table)} (")
            append(columns.entries.joinToString(", ") { (column, type) -> "${quoteIdentifier(requireIdentifier(column, "column"))} $type" })
            if ("created_at" !in columns.keys) {
                append(", created_at $timestampType DEFAULT NOW()")
            }
            append(")")
        }
        connection.createStatement().use { stmt -> stmt.execute(ddl) }
        columns.forEach { (column, type) ->
            val alter = "ALTER TABLE ${quoteIdentifier(schema)}.${quoteIdentifier(table)} ADD COLUMN IF NOT EXISTS ${quoteIdentifier(requireIdentifier(column, "column"))} $type"
            connection.createStatement().use { stmt -> stmt.execute(alter) }
        }
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun normalizeRows(inputData: Any?): List<Map<String, Any?>> =
        when (inputData) {
            null -> emptyList()
            is Map<*, *> -> listOf(inputData.entries.associate { it.key.toString() to it.value })
            is List<*> -> inputData.mapNotNull { item ->
                when (item) {
                    is Map<*, *> -> item.entries.associate { it.key.toString() to it.value }
                    else -> null
                }
            }
            else -> throw IllegalArgumentException("DB_SAVE input must be an object or list of objects")
        }

    /**
     * Implements `asMap` for this source unit.
     */
    private fun asMap(value: Any?): Map<String, Any?> =
        when (value) {
            is Map<*, *> -> value.entries.associate { it.key.toString() to it.value }
            is String -> try {
                objectMapper.readValue(value, object : TypeReference<Map<String, Any?>>() {})
            } catch (_: Exception) {
                emptyMap()
            }
            else -> emptyMap()
        }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseConfig(raw: String?): Map<String, Any?> =
        if (raw.isNullOrBlank()) emptyMap()
        else try {
            objectMapper.readValue(raw, object : TypeReference<Map<String, Any?>>() {})
        } catch (_: Exception) {
            emptyMap()
        }

    /**
     * Implements `resolveSchema` for this source unit.
     */
    private fun resolveSchema(config: Map<String, Any?>, tenantId: UUID): String {
        val own = "tenant_${tenantId.toString().replace("-", "_")}"
        // The schema is handed to the tenant's database role (TenantDatabaseRoleService), so naming
        // another tenant's schema here would not be refused by the database but take it over.
        val configured = config["schema"]?.toString()?.trim()?.ifEmpty { null }
        require(configured == null || configured == own) { "A module can only use the schema of its own tenant" }
        return own
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun requireIdentifier(value: String?, field: String, allowFallback: Boolean = false): String {
        val candidate = value?.trim().orEmpty()
        if (candidate.isBlank() && allowFallback) return "created_at"
        require(identifierRegex.matches(candidate)) { "Invalid $field identifier" }
        return candidate
    }

    /**
     * Implements `quoteIdentifier` for this source unit.
     */
    private fun quoteIdentifier(value: String): String = "\"$value\""

    /** Deletes everything pipelines and the data API stored for a tenant. */
    fun removeTenant(tenantId: UUID) = connection().use { connection ->
        if (isH2(connection)) connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS \"${tenantDatabaseRoleService.roleName(tenantId)}\" CASCADE") }
        else tenantDatabaseRoleService.drop(connection, tenantId)
    }

    private fun isH2(connection: Connection): Boolean =
        runCatching { connection.metaData.databaseProductName.contains("H2", ignoreCase = true) }.getOrDefault(false)

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun connection(): Connection {
        val url = configuredJdbcUrl.orElse("").ifBlank { defaultJdbcUrl }
        val user = configuredUsername.orElse("").ifBlank { defaultUsername }
        val password = configuredPassword.orElse("").ifBlank { defaultPassword }
        return DriverManager.getConnection(url, user, password)
    }

    /**
     * Implements `inferSqlType` for this source unit.
     */
    private fun inferSqlType(value: Any?, h2: Boolean): String =
        when (value) {
            null -> "TEXT"
            is Int, is Long -> "BIGINT"
            is Float, is Double -> "DOUBLE PRECISION"
            is Boolean -> "BOOLEAN"
            is Instant, is OffsetDateTime, is Timestamp -> if (h2) "TIMESTAMP WITH TIME ZONE" else "TIMESTAMPTZ"
            is Map<*, *>, is List<*> -> if (h2) "CLOB" else "JSONB"
            else -> "TEXT"
        }

    /**
     * Implements `mapExplicitType` for this source unit.
     */
    private fun mapExplicitType(value: String?, h2: Boolean): String =
        when (value?.trim()?.uppercase()) {
            "TEXT", "VARCHAR", "VARCHAR(255)" -> "TEXT"
            "BIGINT", "INTEGER", "INT" -> "BIGINT"
            "DOUBLE", "DOUBLE PRECISION", "FLOAT", "NUMERIC" -> "DOUBLE PRECISION"
            "BOOLEAN", "BOOL" -> "BOOLEAN"
            "TIMESTAMPTZ", "TIMESTAMP" -> if (h2) "TIMESTAMP WITH TIME ZONE" else "TIMESTAMPTZ"
            "JSONB", "JSON" -> if (h2) "CLOB" else "JSONB"
            else -> "TEXT"
        }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun normalizeValue(value: Any?): Any? =
        when (value) {
            is Instant -> Timestamp.from(value)
            is OffsetDateTime -> Timestamp.from(value.toInstant())
            is Map<*, *>, is List<*> -> objectMapper.writeValueAsString(value)
            else -> value
        }

    /** JSON columns arrive as a driver object; modules get the value itself. */
    private fun plainValue(value: Any?): Any? = when (value) {
        is PGobject -> {
            val text: String? = value.value
            if (text != null && value.type in setOf("json", "jsonb")) objectMapper.readValue(text, Any::class.java) else text
        }
        is Clob -> value.getSubString(1, value.length().toInt())
        else -> value
    }

    /**
     * Implements `bindValue` for this source unit.
     */
    private fun bindValue(statement: PreparedStatement, index: Int, value: Any?, h2: Boolean) {
        when (value) {
            null -> statement.setNull(index, Types.NULL)
            // Untyped for PostgreSQL, so that the column decides: records carry timestamps and
            // nested values as text, which it refuses for TIMESTAMPTZ and JSONB when typed as text.
            is String if !h2 -> statement.setObject(index, value, Types.OTHER)
            is Timestamp -> statement.setTimestamp(index, value)
            is Int -> statement.setInt(index, value)
            is Long -> statement.setLong(index, value)
            is Float -> statement.setFloat(index, value)
            is Double -> statement.setDouble(index, value)
            is Boolean -> statement.setBoolean(index, value)
            else -> statement.setObject(index, value)
        }
    }

    private companion object {
        /** Platform column that makes DB_SAVE appends idempotent per run, node and row. */
        const val RECORD_KEY_COLUMN = "_dt_record_key"
        const val QUERY_TIMEOUT_SECONDS = 60
        val QUERY_KEYS = setOf("table", "columns", "filters", "orderBy", "orderDirection", "limit")
        val RANGE_OPERATORS = mapOf("gt" to ">", "gte" to ">=", "lt" to "<", "lte" to "<=")
    }
}
