package com.dataturntable.system

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.TimeUnit

/** One PostgreSQL database, reached with the platform's own account. */
class PostgresDatabase(val label: String, jdbcUrl: String, private val user: String, private val password: String, private val tools: Path? = null) {
    private val match = requireNotNull(Regex("jdbc:postgresql://([^:/?]+)(?::(\\d+))?/([^?]+)(?:\\?(.*))?").matchEntire(jdbcUrl)) { "Not a PostgreSQL address: $label" }
    private val host = match.groupValues[1]
    private val port = match.groupValues[2].ifEmpty { "5432" }
    val name = match.groupValues[3]
    private val options = match.groupValues[4].split('&').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    fun <T> connect(database: String = name, use: (Connection) -> T): T {
        val properties = Properties().apply { putAll(options); this["user"] = user; this["password"] = password; this["connectTimeout"] = "10" }
        return DriverManager.getConnection("jdbc:postgresql://$host:$port/$database", properties).use(use)
    }

    fun dump(target: Path) = tool("pg_dump", name, "--format=custom", "--file=$target")

    /** Roles that can own tables here, such as those of the tenants. A dump names them but does not hold them. */
    fun roles(): List<String> = connect { c -> c.all("SELECT rolname FROM pg_roles WHERE rolname !~ '^pg_' AND (NOT rolsuper OR rolname = current_user) ORDER BY rolname") }

    fun createMissingRoles(names: List<String>) = connect { c ->
        (names - c.all("SELECT rolname FROM pg_roles").toSet()).filter(ROLE::matches).forEach { c.run("CREATE ROLE ${quoted(it)} NOLOGIN"); c.run("GRANT ${quoted(it)} TO CURRENT_USER") }
    }

    /**
     * Loads [dump] into a new database. TimescaleDB needs its background work stopped meanwhile.
     * Nothing touches the database in use.
     */
    fun restoreInto(database: String, dump: Path) {
        val timescale = connect { it.first("SELECT 1 FROM pg_extension WHERE extname = 'timescaledb'") != null }
        connect("postgres") { it.run("CREATE DATABASE ${quoted(database)} TEMPLATE template0") }
        if (timescale) connect(database) { it.run("CREATE EXTENSION IF NOT EXISTS timescaledb"); it.run("SELECT timescaledb_pre_restore()") }
        tool("pg_restore", database, "--exit-on-error", dump.toString())
        if (timescale) connect(database) { it.run("SELECT timescaledb_post_restore()") }
        connect(database) { it.run("ANALYZE") }
    }

    fun drop(database: String) = connect("postgres") { it.run("DROP DATABASE IF EXISTS ${quoted(database)} WITH (FORCE)") }

    /** Puts [database] in the place of the one in use, which is kept as [keepAs] and accepts no connections. */
    fun swapIn(database: String, keepAs: String) = connect("postgres") { c ->
        c.run("ALTER DATABASE ${quoted(name)} WITH ALLOW_CONNECTIONS false")
        try {
            c.rename(name, keepAs)
        } catch (e: Exception) {
            c.run("ALTER DATABASE ${quoted(name)} WITH ALLOW_CONNECTIONS true")
            throw e
        }
        try {
            c.rename(database, name)
        } catch (e: Exception) {
            c.rename(keepAs, name)
            c.run("ALTER DATABASE ${quoted(name)} WITH ALLOW_CONNECTIONS true")
            throw e
        }
    }

    /** Undoes [swapIn]; the restored database is dropped. */
    fun swapBack(keptAs: String) = connect("postgres") { c ->
        c.run("DROP DATABASE IF EXISTS ${quoted(name)} WITH (FORCE)")
        c.rename(keptAs, name)
        c.run("ALTER DATABASE ${quoted(name)} WITH ALLOW_CONNECTIONS true")
    }

    private fun Connection.rename(from: String, to: String) {
        for (attempt in 1..RENAME_ATTEMPTS) {
            prepareStatement("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = ? AND pid <> pg_backend_pid()").use { it.setString(1, from); it.executeQuery() }
            try {
                return run("ALTER DATABASE ${quoted(from)} RENAME TO ${quoted(to)}")
            } catch (e: java.sql.SQLException) {
                // Ended sessions take a moment to go away.
                if (e.sqlState != OBJECT_IN_USE || attempt == RENAME_ATTEMPTS) throw e
                Thread.sleep(200)
            }
        }
    }

    private fun tool(program: String, database: String, vararg arguments: String) {
        val errors = Files.createTempFile("dt-$program", ".log")
        try {
            val process = ProcessBuilder(listOf(tools?.resolve(program)?.toString() ?: program, "--host=$host", "--port=$port", "--username=$user", "--dbname=$database", "--no-password") + arguments)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(errors.toFile())
                .apply { environment()["PGPASSWORD"] = password; options["sslmode"]?.let { environment()["PGSSLMODE"] = it } }.start()
            if (!process.waitFor(TOOL_HOURS, TimeUnit.HOURS)) { process.destroyForcibly(); throw IllegalStateException("$program did not finish within $TOOL_HOURS hours") }
            check(process.exitValue() == 0) { "$program failed for $label: ${Files.readString(errors).trim().takeLast(800)}" }
        } finally {
            Files.deleteIfExists(errors)
        }
    }

    companion object {
        private val ROLE = Regex("[A-Za-z0-9_-]{1,63}")
        private const val RENAME_ATTEMPTS = 50
        private const val OBJECT_IN_USE = "55006"
        private const val TOOL_HOURS = 12L

        fun quoted(identifier: String) = "\"" + identifier.replace("\"", "\"\"") + "\""
        fun Connection.run(sql: String) { createStatement().use { it.execute(sql) } }
        fun Connection.first(sql: String): String? = createStatement().use { s -> s.executeQuery(sql).use { if (it.next()) it.getString(1) else null } }
        fun Connection.all(sql: String): List<String> = createStatement().use { s -> s.executeQuery(sql).use { r -> buildList { while (r.next()) add(r.getString(1)) } } }
    }
}
