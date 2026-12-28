package com.dataturntable.api

import com.dataturntable.auth.User
import com.dataturntable.grafana.GrafanaDataToken
import com.dataturntable.security.SecurityUtils
import com.dataturntable.service.TenantDatabaseRoleService
import jakarta.annotation.security.PermitAll
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.sql.Clob
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Optional
import java.util.UUID

/**
 * What the Grafana data source queries (INT-01). Grafana's server adds the tenant's token and the
 * name of the signed-in user, and every query checks the permissions that user has now.
 */
@Path("/api/grafana/v1/{tenantId}")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@PermitAll
class GrafanaDataResource {
    @Inject lateinit var em: EntityManager
    @Inject lateinit var tokens: GrafanaDataToken
    @Inject lateinit var roles: TenantDatabaseRoleService

    @ConfigProperty(name = "dataturntable.pipeline-data.jdbc.url") lateinit var url: Optional<String>
    @ConfigProperty(name = "dataturntable.pipeline-data.jdbc.username") lateinit var username: Optional<String>
    @ConfigProperty(name = "dataturntable.pipeline-data.jdbc.password") lateinit var password: Optional<String>
    @ConfigProperty(name = "quarkus.datasource.jdbc.url") lateinit var defaultUrl: String
    @ConfigProperty(name = "quarkus.datasource.username", defaultValue = "") lateinit var defaultUsername: String
    @ConfigProperty(name = "quarkus.datasource.password", defaultValue = "") lateinit var defaultPassword: String

    private val log = Logger.getLogger(GrafanaDataResource::class.java)

    data class Filter(var field: String = "", var values: List<String> = emptyList())

    class Query {
        var table: String = ""
        var from: Long? = null
        var to: Long? = null
        /** Columns to return, or `tags.<name>` for an entry of a JSON column. Empty: all columns. */
        var fields: List<String> = emptyList()
        /** One series per combination of these. */
        var labels: List<String> = emptyList()
        /** avg, min, max, sum or count per interval; null returns the rows. */
        var aggregate: String? = null
        var intervalMs: Long = 60_000
        var filters: List<Filter> = emptyList()
    }

    private data class Column(val name: String, val type: String)

    private fun refuse(status: Int, message: String): Nothing = throw WebApplicationException(Response.status(status).entity(mapOf("error" to message)).build())

    private fun authorize(tenantId: String, token: String?, login: String?): UUID {
        val tenant = runCatching { UUID.fromString(tenantId) }.getOrNull() ?: refuse(404, "Unknown tenant")
        if (!tokens.matches(tenant, token)) refuse(401, "Not a data source of this platform")
        val user = login?.let {
            em.createQuery("SELECT u FROM User u WHERE lower(u.email) = :email AND u.isActive = true AND u.isServiceAccount = false", User::class.java)
                .setParameter("email", it.lowercase()).resultList.firstOrNull()
        } ?: refuse(403, "Grafana account without a platform account")
        if (!SecurityUtils.canAccessTenant(user, tenantId) || !SecurityUtils.hasAbility(user, tenantId, "data:read")) refuse(403, "You may not read the data of this tenant")
        return tenant
    }

    @GET
    @Path("/tables")
    fun tables(@PathParam("tenantId") id: String, @HeaderParam(TOKEN) token: String?, @HeaderParam(USER) login: String?): Response {
        val tenant = authorize(id, token, login)
        return answer(tenant) { connection ->
            connection.prepareStatement("SELECT table_name FROM information_schema.tables WHERE table_schema = ? ORDER BY table_name").use { statement ->
                statement.setString(1, roles.roleName(tenant))
                statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }
    }

    @GET
    @Path("/tables/{table}/columns")
    fun columns(@PathParam("tenantId") id: String, @PathParam("table") table: String, @HeaderParam(TOKEN) token: String?, @HeaderParam(USER) login: String?): Response {
        val tenant = authorize(id, token, login)
        return answer(tenant) { connection ->
            val columns = columns(connection, tenant, table)
            // Entries of JSON columns, from the latest rows.
            val nested = columns.filter { it.type == JSON }.flatMap { json ->
                connection.createStatement().use { statement ->
                    statement.queryTimeout = TIMEOUT_SECONDS
                    statement.executeQuery("SELECT DISTINCT jsonb_object_keys(c) FROM (SELECT ${quoted(json.name)}::jsonb AS c FROM ${name(tenant, table)} LIMIT 1000) s WHERE jsonb_typeof(c) = 'object' ORDER BY 1 LIMIT 100")
                        .use { rs -> buildList { while (rs.next()) rs.getString(1).let { key -> if (KEY.matches(key)) add(Column("${json.name}.$key", TEXT)) } } }
                }
            }
            columns + nested
        }
    }

    /** The different values of one field, for dashboard variables. */
    @GET
    @Path("/tables/{table}/values/{field}")
    fun values(@PathParam("tenantId") id: String, @PathParam("table") table: String, @PathParam("field") field: String, @HeaderParam(TOKEN) token: String?, @HeaderParam(USER) login: String?): Response {
        val tenant = authorize(id, token, login)
        return answer(tenant) { connection ->
            val expression = text(field, columns(connection, tenant, table))
            connection.createStatement().use { statement ->
                statement.queryTimeout = TIMEOUT_SECONDS
                statement.executeQuery("SELECT DISTINCT $expression FROM ${name(tenant, table)} WHERE $expression IS NOT NULL ORDER BY 1 LIMIT 1000").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }
    }

    @POST
    @Path("/query")
    fun query(@PathParam("tenantId") id: String, @HeaderParam(TOKEN) token: String?, @HeaderParam(USER) login: String?, query: Query): Response {
        val tenant = authorize(id, token, login)
        return answer(tenant) { connection -> run(connection, tenant, query) }
    }

    private fun run(connection: Connection, tenant: UUID, query: Query): Map<String, Any?> {
        val columns = columns(connection, tenant, query.table)
        val times = columns.filter { it.type == TIME }.map { it.name }
        val time = listOf("time", "created_at").firstOrNull { it in times } ?: times.firstOrNull()
        val where = mutableListOf<String>()
        val parameters = mutableListOf<Any>()
        if (time != null) {
            query.from?.let { where += "${quoted(time)} >= ?"; parameters += Timestamp.from(Instant.ofEpochMilli(it)) }
            query.to?.let { where += "${quoted(time)} <= ?"; parameters += Timestamp.from(Instant.ofEpochMilli(it)) }
        }
        for (filter in query.filters.filter { it.field.isNotBlank() && it.values.isNotEmpty() }) {
            where += "${text(filter.field, columns)} IN (${filter.values.joinToString { "?" }})"
            parameters.addAll(filter.values)
        }
        val condition = if (where.isEmpty()) "" else " WHERE ${where.joinToString(" AND ")}"
        val labels = query.labels.map { "${text(it, columns)} AS ${quoted(it)}" }
        val sql: String
        val aggregate = query.aggregate
        if (aggregate == null) {
            val fields = query.fields.ifEmpty { columns.map { it.name } }.filter { it !in query.labels }
            val selected = (listOfNotNull(time) + fields).distinct().map { field -> if (columns.any { it.name == field }) quoted(field) else "${text(field, columns)} AS ${quoted(field)}" } + labels
            // The latest rows when there are more than the limit.
            sql = "SELECT ${selected.joinToString()} FROM ${name(tenant, query.table)}$condition${if (time != null) " ORDER BY ${quoted(time)} DESC" else ""} LIMIT ${MAX_ROWS + 1}"
        } else {
            if (aggregate !in AGGREGATES) refuse(400, "Unknown calculation: $aggregate")
            if (time == null) refuse(400, "The table has no column with a time")
            if (query.fields.isEmpty()) refuse(400, "Choose at least one value")
            val step = query.intervalMs.coerceIn(1, MAX_INTERVAL_MS)
            val bucket = "CAST(FLOOR(EXTRACT(EPOCH FROM ${quoted(time)}) * 1000 / $step) * $step AS BIGINT) AS ${quoted(time)}"
            val values = query.fields.map { field -> (if (aggregate == "count") "COUNT(${text(field, columns)})" else "$aggregate(${number(field, columns)})") + " AS ${quoted(field)}" }
            val groups = (1..1 + labels.size).joinToString()
            sql = "SELECT ${(listOf(bucket) + labels + values).joinToString()} FROM ${name(tenant, query.table)}$condition GROUP BY $groups ORDER BY 1 DESC LIMIT ${MAX_ROWS + 1}"
        }
        return connection.prepareStatement(sql).use { statement ->
            statement.queryTimeout = TIMEOUT_SECONDS
            statement.fetchSize = 1000
            parameters.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
            statement.executeQuery().use { rs ->
                val meta = rs.metaData
                val names = (1..meta.columnCount).map(meta::getColumnLabel)
                val types = names.mapIndexed { i, name -> if (name == time) TIME else kind(meta.getColumnType(i + 1), meta.getColumnTypeName(i + 1)) }
                val rows = ArrayList<List<Any?>>()
                while (rs.next()) rows += names.indices.map { plain(rs.getObject(it + 1)) }
                val truncated = rows.size > MAX_ROWS
                if (truncated) rows.removeLast()
                if (time != null) rows.reverse()
                mapOf("time" to time, "columns" to names.mapIndexed { i, name -> mapOf("name" to name, "type" to types[i], "label" to (name in query.labels)) }, "rows" to rows, "truncated" to truncated)
            }
        }
    }

    // ── Names and types ──────────────────────────────────────────────────────

    private fun columns(connection: Connection, tenant: UUID, table: String): List<Column> {
        if (!TABLE.matches(table)) refuse(400, "Invalid table name")
        val found = connection.metaData.getColumns(null, roles.roleName(tenant), table.replace("_", "\\_"), null).use { rs ->
            buildList { while (rs.next()) if (rs.getString("TABLE_NAME") == table) add(Column(rs.getString("COLUMN_NAME"), kind(rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME")))) }
        }
        return found.filter { it.name != "tenant_id" }.ifEmpty { refuse(404, "Unknown table: $table") }
    }

    private fun kind(type: Int, name: String): String = when (type) {
        Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE, Types.DATE -> TIME
        Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.REAL, Types.FLOAT, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL -> NUMBER
        Types.BOOLEAN, Types.BIT -> "boolean"
        else -> if (name.lowercase().startsWith("json")) JSON else TEXT
    }

    private fun name(tenant: UUID, table: String) = "${quoted(roles.roleName(tenant))}.${quoted(table)}"

    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    /** An existing column, or an entry of an existing JSON column, as text. */
    private fun text(field: String, columns: List<Column>): String {
        if (columns.any { it.name == field }) return "CAST(${quoted(field)} AS VARCHAR)"
        val json = columns.firstOrNull { it.type == JSON && field.startsWith("${it.name}.") }
        val key = field.substringAfter('.')
        if (json == null || !KEY.matches(key)) refuse(400, "Unknown field: $field")
        return "(${quoted(json.name)} ->> '$key')"
    }

    private fun number(field: String, columns: List<Column>): String {
        val column = columns.firstOrNull { it.name == field }
        if (column != null && column.type != NUMBER) refuse(400, "$field is not a number")
        // Text that is no number counts as missing instead of failing the whole query.
        return if (column != null) quoted(field) else text(field, columns).let { "CASE WHEN $it ~ '^-?[0-9]+([.][0-9]+)?([eE][-+]?[0-9]+)?$' THEN CAST($it AS DOUBLE PRECISION) END" }
    }

    private fun plain(value: Any?): Any? = when (value) {
        null, is Boolean, is String -> value
        is Double -> value.takeIf { it.isFinite() }
        is Number -> value
        is Timestamp -> value.time
        is OffsetDateTime -> value.toInstant().toEpochMilli()
        is java.sql.Date -> value.time
        is Clob -> value.characterStream.use { it.readText() }
        else -> value.toString()
    }

    private fun answer(tenant: UUID, block: (Connection) -> Any?): Response = try {
        val connection = DriverManager.getConnection(url.filter { it.isNotBlank() }.orElse(defaultUrl), username.filter { it.isNotBlank() }.orElse(defaultUsername), password.filter { it.isNotBlank() }.orElse(defaultPassword))
        connection.use {
            if (!it.metaData.databaseProductName.contains("H2")) roles.ensureRoleAndSchema(it, tenant, roles.roleName(tenant))
            Response.ok(roles.withTenantRole(it, tenant) { block(it) }).build()
        }
    } catch (e: SQLException) {
        log.warnf("Grafana query of tenant %s failed: %s", tenant, e.message)
        Response.status(400).entity(mapOf("error" to if (e.sqlState == "57014") "The query took longer than $TIMEOUT_SECONDS seconds" else "The query failed: ${e.message}")).build()
    }

    companion object {
        const val TOKEN = "X-Dataturntable-Token"
        /** Set by Grafana's server (`send_user_header`), which overwrites what a browser sends. */
        const val USER = "X-Grafana-User"
        private const val TIME = "time"
        private const val NUMBER = "number"
        private const val TEXT = "string"
        private const val JSON = "json"
        private const val MAX_ROWS = 20_000
        private const val MAX_INTERVAL_MS = 366L * 24 * 3_600_000
        private const val TIMEOUT_SECONDS = 30
        private val AGGREGATES = setOf("avg", "min", "max", "sum", "count")
        private val TABLE = Regex("[A-Za-z0-9_]{1,63}")
        private val KEY = Regex("[A-Za-z0-9_ .:/-]{1,100}")
    }
}
