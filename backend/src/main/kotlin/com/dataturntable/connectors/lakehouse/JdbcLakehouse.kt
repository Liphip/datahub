package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.inbox.InboxContent
import com.dataturntable.connectors.inbox.InboxItem
import com.dataturntable.connectors.inbox.InboxSource
import com.dataturntable.connectors.inbox.bool
import com.dataturntable.connectors.inbox.int
import com.dataturntable.connectors.inbox.str
import java.math.BigDecimal
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Driver
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.Properties
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * SQL engines a tenant can choose. Tenants never write JDBC URLs: driver URLs accept options
 * that load classes, read files or run scripts. They give host, port, database and the listed
 * [options]; everything else is fixed here.
 *
 * PostgreSQL and Trino drivers are bundled. The others are found in the driver directory
 * (`dataturntable.connectors.jdbc.driver-dir`), where the system administrator puts the jar.
 */
object JdbcEngines {
    val HOST = Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,252})")
    val DATABASE = Regex("[A-Za-z0-9_./-]{0,200}")
    private val OPTION_VALUE = Regex("[A-Za-z0-9_./ -]{1,300}")

    class Engine(
        val name: String,
        val port: Int,
        val bundled: Boolean,
        val options: Map<String, String> = emptyMap(),
        /** Multi-row inserts are bounded: every row of a statement adds one parameter per column. */
        val rowsPerInsert: Int = 500,
        val url: (host: String, port: Int, database: String) -> String,
        val properties: (tls: Boolean, database: String) -> Map<String, String> = { _, _ -> emptyMap() },
    )

    private val engines = listOf(
        Engine("postgresql", 5432, true, url = { h, p, d -> "jdbc:postgresql://$h:$p/$d" }, properties = { tls, _ ->
            if (tls) mapOf("sslmode" to "verify-full", "sslfactory" to "org.postgresql.ssl.DefaultJavaSSLFactory") else mapOf("sslmode" to "disable")
        }),
        Engine("trino", 443, true, rowsPerInsert = 100, url = { h, p, d -> "jdbc:trino://$h:$p/$d" }, properties = { tls, _ -> mapOf("SSL" to tls.toString()) }),
        Engine("databricks", 443, false, mapOf("httpPath" to "httpPath"), rowsPerInsert = 100, url = { h, p, d -> "jdbc:databricks://$h:$p/$d" },
            properties = { _, _ -> mapOf("AuthMech" to "3", "SSL" to "1") }),
        Engine("snowflake", 443, false, mapOf("warehouse" to "warehouse", "role" to "role", "sqlSchema" to "schema"), url = { h, p, _ -> "jdbc:snowflake://$h:$p/" },
            properties = { _, d -> if (d.isEmpty()) emptyMap() else mapOf("db" to d) }),
        // Dremio and other servers that speak Arrow Flight SQL.
        Engine("arrow-flight-sql", 32010, false, rowsPerInsert = 100, url = { h, p, _ -> "jdbc:arrow-flight-sql://$h:$p/" },
            properties = { tls, _ -> mapOf("useEncryption" to tls.toString()) }),
    ).associateBy { it.name }

    fun require(name: String): Engine = engines[name.lowercase()] ?: throw IllegalArgumentException("engine must be one of ${engines.keys.joinToString()}")

    private val external = ConcurrentHashMap<Path, URLClassLoader>()

    private fun driver(url: String, engine: Engine, directory: Path): Driver {
        fun find(loader: ClassLoader) = ServiceLoader.load(Driver::class.java, loader).firstOrNull { runCatching { it.acceptsURL(url) }.getOrDefault(false) }
        if (engine.bundled) return when (engine.name) {
            "postgresql" -> org.postgresql.Driver()
            else -> io.trino.jdbc.TrinoDriver()
        }
        val jars = if (Files.isDirectory(directory)) Files.list(directory).use { s -> s.filter { it.toString().endsWith(".jar") }.sorted().toList() } else emptyList()
        val loader = external.computeIfAbsent(directory) { URLClassLoader(jars.map { it.toUri().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()) }
        return find(loader) ?: throw IllegalStateException(
            "No JDBC driver for ${engine.name} is installed. A system administrator has to put its jar into $directory and restart the platform")
    }

    fun connect(config: Map<String, Any?>, policy: DestinationPolicy, driverDir: Path): Connection {
        val engine = require(config.str("engine") ?: throw IllegalArgumentException("SQL connector has no engine"))
        val host = config.str("host")?.also { kotlin.require(HOST.matches(it)) { "Invalid host" } } ?: throw IllegalArgumentException("SQL connector has no host")
        policy.check(host)
        val database = config.str("database").orEmpty().also { kotlin.require(DATABASE.matches(it)) { "Invalid database" } }
        val port = config.int("port", engine.port).also { kotlin.require(it in 1..65535) { "Invalid port" } }
        val url = engine.url(host, port, database)
        val properties = Properties()
        engine.properties(config.bool("tls", true), database).forEach { (k, v) -> properties[k] = v }
        engine.options.forEach { (field, property) ->
            config.str(field)?.let { v -> kotlin.require(OPTION_VALUE.matches(v)) { "Invalid value for $field" }; properties[property] = v }
        }
        properties["user"] = config.str("username") ?: "dataturntable"
        config.str("password")?.let { properties["password"] = it }
        return driver(url, engine, driverDir).connect(url, properties) ?: throw IllegalStateException("The ${engine.name} driver refused the connection")
    }

    /** `catalog.schema.table` with every part quoted, so that a name cannot carry SQL. */
    fun quoted(connection: Connection, name: String): String {
        val quote = connection.metaData.identifierQuoteString?.trim()?.ifEmpty { null } ?: "\""
        return name.split('.').joinToString(".") { part ->
            kotlin.require(part.isNotBlank()) { "Invalid name '$name'" }
            quote + part.trim().replace(quote, quote + quote) + quote
        }
    }

    fun quotedColumn(connection: Connection, name: String): String {
        val quote = connection.metaData.identifierQuoteString?.trim()?.ifEmpty { null } ?: "\""
        return quote + name.replace(quote, quote + quote) + quote
    }
}

/**
 * Inserts batches into an existing table. Where the engine has transactions a batch is written
 * completely or not at all. A confirmation that gets lost afterwards leads to a second insert
 * unless `batchColumn` names a text column for the batch id, which is then checked first.
 */
class JdbcSink(private val config: Map<String, Any?>, private val policy: DestinationPolicy, private val driverDir: Path) : BatchSink {
    private class Column(val name: String, val type: Int, val typeName: String)

    override fun write(batch: SinkBatch): Map<Int, String> = JdbcEngines.connect(config, policy, driverDir).use { connection ->
        val engine = JdbcEngines.require(config.str("engine")!!)
        val table = JdbcEngines.quoted(connection, config.str("table") ?: throw IllegalArgumentException("SQL connector has no table"))
        val columns = connection.createStatement().use { s ->
            s.executeQuery("SELECT * FROM $table WHERE 1 = 0").use { r ->
                (1..r.metaData.columnCount).map { Column(r.metaData.getColumnName(it), r.metaData.getColumnType(it), r.metaData.getColumnTypeName(it).lowercase()) }
            }
        }
        val batchColumn = config.str("batchColumn")
        // Field names match exactly, or without case when that is unambiguous.
        fun column(name: String) = columns.firstOrNull { it.name == name } ?: columns.filter { it.name.equals(name, ignoreCase = true) }.singleOrNull()
        kotlin.require(batchColumn == null || column(batchColumn) != null) { "Table has no column '$batchColumn' for the batch id" }

        val rejected = LinkedHashMap<Int, String>()
        val rows = batch.records.mapIndexedNotNull { i, record ->
            try {
                val row = LinkedHashMap<Column, Any>()
                for ((name, value) in record) {
                    if (value == null) continue
                    val target = column(name) ?: throw IllegalArgumentException("The table has no column '$name'")
                    row[target] = convert(target, value)
                }
                kotlin.require(row.isNotEmpty()) { "The record has no values" }
                row
            } catch (e: IllegalArgumentException) { rejected[i] = e.message!!; null }
        }
        if (rows.isEmpty()) return rejected
        val transactional = runCatching { connection.metaData.supportsTransactions() && engine.name == "postgresql" }.getOrDefault(false)
        if (transactional) connection.autoCommit = false
        val used = columns.filter { c -> rows.any { c in it } }
        rows.chunked(minOf(engine.rowsPerInsert, 30_000 / (used.size + 1))).forEachIndexed { n, part ->
            val partId = "${batch.id}-$n"
            if (batchColumn != null && exists(connection, table, column(batchColumn)!!, partId)) return@forEachIndexed
            insert(connection, table, used, part, batchColumn?.let { column(it)!! to partId })
        }
        if (transactional) connection.commit()
        rejected
    }

    private fun exists(connection: Connection, table: String, column: Column, id: String): Boolean =
        connection.prepareStatement("SELECT count(*) FROM $table WHERE ${JdbcEngines.quotedColumn(connection, column.name)} = ?").use { s ->
            s.setString(1, id)
            s.executeQuery().use { it.next() && it.getLong(1) > 0 }
        }

    /** One statement per part: engines without transactions still apply a single INSERT as a whole. */
    private fun insert(connection: Connection, table: String, used: List<Column>, rows: List<Map<Column, Any>>, batch: Pair<Column, String>?) {
        val columns = used.filter { it !== batch?.first } + listOfNotNull(batch?.first)
        val names = columns.joinToString { JdbcEngines.quotedColumn(connection, it.name) }
        val marks = columns.joinToString(prefix = "(", postfix = ")") { "?" }
        connection.prepareStatement("INSERT INTO $table ($names) VALUES ${rows.joinToString { marks }}").use { s ->
            var i = 1
            for (row in rows) for (column in columns) {
                bind(s, i++, column, if (column === batch?.first) batch.second else row[column])
            }
            s.executeUpdate()
        }
    }

    private fun bind(s: PreparedStatement, index: Int, column: Column, value: Any?) {
        when {
            value == null -> s.setNull(index, column.type)
            column.type == Types.OTHER -> s.setObject(index, value, Types.OTHER)
            else -> s.setObject(index, value)
        }
    }

    private fun convert(column: Column, value: Any): Any = try {
        when (column.type) {
            Types.BOOLEAN, Types.BIT -> value as? Boolean ?: value.toString().lowercase().toBooleanStrict()
            Types.TINYINT, Types.SMALLINT, Types.INTEGER -> BigDecimal(value.toString()).intValueExact()
            Types.BIGINT -> BigDecimal(value.toString()).longValueExact()
            Types.REAL, Types.FLOAT, Types.DOUBLE -> BigDecimal(value.toString()).toDouble()
            Types.NUMERIC, Types.DECIMAL -> BigDecimal(value.toString())
            Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> Timestamp.from(RecordTypes.instant(value))
            Types.DATE -> java.sql.Date.valueOf(value.toString().take(10))
            else -> if (value is Map<*, *> || value is Collection<*>) RecordTypes.json(value) else value.toString()
        }
    } catch (e: Exception) {
        throw IllegalArgumentException("Column '${column.name}' (${column.typeName}) cannot take the value '${value.toString().take(80)}'", e)
    }
}

/** Where a JDBC input keeps its read position. */
interface CursorStore {
    fun load(): Pair<String?, String?>
    fun save(position: String?, pending: String?)
}

/**
 * Reads new rows of a table by a growing column (a serial number or an ingest timestamp).
 * The range of a read is fixed in [cursor] before any row is queued, so a read that a crash
 * interrupts is repeated with the same rows. Rows committed late with a value that was already
 * passed are not seen; `lagSeconds` leaves time for them when the column is a timestamp.
 */
class JdbcInboxSource(private val config: Map<String, Any?>, policy: DestinationPolicy, driverDir: Path, private val cursor: CursorStore) : InboxSource {
    private val connection = JdbcEngines.connect(config, policy, driverDir)
    private val table = JdbcEngines.quoted(connection, config.str("table") ?: throw IllegalArgumentException("SQL connector has no table"))
    private val column = JdbcEngines.quotedColumn(connection, config.str("cursorColumn") ?: throw IllegalArgumentException("SQL connector has no cursor column"))
    private val limit = config.int("maxRowsPerPoll", 10_000).coerceIn(1, 1_000_000)

    override fun list(): List<InboxItem> {
        val (position, open) = cursor.load()
        val from = position ?: config.str("startAt")?.let(::startValue)
        val to = open ?: next(from) ?: return emptyList()
        if (open == null) cursor.save(position, to)
        return listOf(InboxItem("rows|${from.orEmpty()}|$to", "${config.str("table")} up to ${to.drop(2)}", null, Instant.now(), to, mapOf("table" to config.str("table"))))
    }

    /** The highest cursor value of the next [limit] rows. */
    private fun next(from: String?): String? {
        val lag = config.int("lagSeconds", 0)
        val conditions = listOfNotNull("$column IS NOT NULL", from?.let { "$column > ?" }, if (lag > 0) "$column <= ?" else null)
        val sql = "SELECT max(c) FROM (SELECT $column AS c FROM $table WHERE ${conditions.joinToString(" AND ")} ORDER BY $column LIMIT $limit) q"
        return connection.prepareStatement(sql).use { s ->
            var i = 1
            from?.let { s.setObject(i++, decode(it)) }
            if (lag > 0) s.setObject(i, Timestamp.from(Instant.now().minusSeconds(lag.toLong())))
            s.executeQuery().use { r -> if (r.next()) encode(r, 1) else null }
        }
    }

    override fun read(item: InboxItem): List<InboxContent> {
        val from = item.key.removePrefix("rows|").removeSuffix("|${item.ref}").ifEmpty { null }
        val sql = "SELECT * FROM $table WHERE $column <= ?" + (from?.let { " AND $column > ?" } ?: "") + " ORDER BY $column"
        val records = ArrayList<Map<String, Any?>>()
        connection.prepareStatement(sql).use { s ->
            s.fetchSize = 1000
            s.setObject(1, decode(item.ref))
            from?.let { s.setObject(2, decode(it)) }
            s.executeQuery().use { r ->
                while (r.next()) {
                    // More than the limit only when very many rows share the last cursor value.
                    if (records.size >= limit + 1_000_000) throw IllegalStateException("Too many rows with the same cursor value")
                    records += (1..r.metaData.columnCount).associate { r.metaData.getColumnLabel(it) to value(r, it) }
                }
            }
        }
        return listOf(InboxContent(item.name, null, ByteArray(0), records = records))
    }

    override fun acknowledge(item: InboxItem) = cursor.save(item.ref, null)

    override fun close() = connection.close()

    private fun value(r: ResultSet, i: Int): Any? = when (r.metaData.getColumnType(i)) {
        Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> r.getTimestamp(i)?.toInstant()?.toString()
        Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.REAL, Types.FLOAT, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL,
        Types.BOOLEAN, Types.BIT -> r.getObject(i)
        Types.BINARY, Types.VARBINARY -> RecordTypes.toJson(r.getBytes(i))
        else -> r.getObject(i)?.toString()
    }

    // The value is kept as text with its kind, because the comparison must use the column's type.
    private fun encode(r: ResultSet, i: Int): String? = when (r.metaData.getColumnType(i)) {
        Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> r.getTimestamp(i)?.let { "t:${it.toInstant()}" }
        Types.DATE -> r.getDate(i)?.let { "d:$it" }
        Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> r.getLong(i).takeUnless { r.wasNull() }?.let { "l:$it" }
        Types.REAL, Types.FLOAT, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL -> r.getBigDecimal(i)?.let { "n:${it.toPlainString()}" }
        else -> r.getString(i)?.let { "s:$it" }
    }

    private fun decode(text: String): Any = text.drop(2).let { v ->
        when (text.take(2)) {
            "t:" -> Timestamp.from(Instant.parse(v))
            "d:" -> java.sql.Date.valueOf(v)
            "l:" -> v.toLong()
            "n:" -> BigDecimal(v)
            else -> v
        }
    }

    private fun startValue(raw: String): String = raw.toLongOrNull()?.let { "l:$it" } ?: runCatching { "t:${RecordTypes.instant(raw)}" }.getOrElse { "s:$raw" }
}
