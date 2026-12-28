package com.dataturntable.system

import com.dataturntable.audit.AuditService
import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.system.PostgresDatabase.Companion.all
import com.dataturntable.system.PostgresDatabase.Companion.first
import com.dataturntable.system.PostgresDatabase.Companion.run
import com.dataturntable.test.PostgresTestProfile
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.smallrye.config.PropertiesConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.eclipse.microprofile.config.Config
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant

/** Backs up and restores the application's own database while it is connected, and a second one. */
@QuarkusTest
@TestProfile(PostgresTestProfile::class)
@EnabledIf("com.dataturntable.test.PostgresTestProfile#available")
class BackupRestoreTest {
    @Inject lateinit var config: Config
    @Inject lateinit var em: EntityManager
    @Inject lateinit var state: SystemStateStore
    @Inject lateinit var audit: AuditService
    @Inject lateinit var role: RuntimeRoleConfig
    @Inject lateinit var flyway: org.flywaydb.core.Flyway

    @TempDir lateinit var directory: Path

    private val url get() = config.getValue("quarkus.datasource.jdbc.url", String::class.java)
    private val user get() = config.getValue("quarkus.datasource.username", String::class.java)
    private val password get() = config.getValue("quarkus.datasource.password", String::class.java)
    private val platform get() = PostgresDatabase("platform", url, user, password)
    private val pipelineUrl get() = url.substringBefore('?').substringBeforeLast('/') + "/$PIPELINE"
    private val pipeline get() = PostgresDatabase("pipeline-data", pipelineUrl, user, password)

    /** The programs of the server's version, whatever is installed where the tests run. */
    private fun tools(): Path = Files.createDirectories(directory.resolve("tools")).also { tools ->
        for (program in listOf("pg_dump", "pg_restore")) {
            val script = Files.writeString(tools.resolve(program), "#!/bin/sh\nexec docker run --rm --network host -u \"$(id -u):$(id -g)\" -e PGPASSWORD -v /tmp:/tmp postgres:18 $program \"$@\"\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    private val dashboards get() = PostgresDatabase("dashboards", pipelineUrl.replace(PIPELINE, DASHBOARDS), user, password)

    private fun service(withDashboards: Boolean = false) = BackupService(
        SmallRyeConfigBuilder().withSources(PropertiesConfigSource(mapOf(
            "quarkus.datasource.jdbc.url" to url, "quarkus.datasource.username" to user, "quarkus.datasource.password" to password,
            "dataturntable.pipeline-data.jdbc.url" to pipelineUrl, "dataturntable.pipeline-data.jdbc.username" to user, "dataturntable.pipeline-data.jdbc.password" to password,
            "dataturntable.backup.directory" to directory.resolve("backups").toString(), "dataturntable.backup.tools-directory" to tools().toString(),
        ) + (if (withDashboards) mapOf("dataturntable.backup.dashboards.jdbc-url" to pipelineUrl.replace(PIPELINE, DASHBOARDS),
            "dataturntable.backup.dashboards.username" to user, "dataturntable.backup.dashboards.password" to password) else emptyMap()), "test", 1000)).build(), em, state, audit, role, flyway)

    private fun BackupService.finished(): BackupService.Activity {
        val until = Instant.now().plusSeconds(120)
        while (Instant.now().isBefore(until)) {
            runCatching { activity() }.getOrNull()?.takeIf { it.status != "RUNNING" }?.let { return it }
            Thread.sleep(200)
        }
        throw AssertionError("The backup or restore did not finish")
    }

    private fun preparePipelineData() {
        pipeline.drop(PIPELINE)
        platform.connect("postgres") { it.run("CREATE DATABASE $PIPELINE"); it.run("DROP ROLE IF EXISTS $TENANT") }
        pipeline.connect {
            it.run("CREATE ROLE $TENANT NOLOGIN"); it.run("CREATE SCHEMA s1"); it.run("CREATE TABLE s1.readings (v int)"); it.run("ALTER TABLE s1.readings OWNER TO $TENANT")
            it.run("GRANT ALL ON SCHEMA s1 TO $TENANT"); it.run("INSERT INTO s1.readings VALUES (1), (2)")
        }
    }

    @Test
    fun `a restore brings back both databases, roles included, and keeps the replaced ones`() {
        preparePipelineData()
        val service = service()
        QuarkusTransaction.requiringNew().run { audit.record(null, null, "test.before", "test", null) }
        val id = service.startBackup(null)
        service.finished().let { assertEquals("SUCCEEDED", it.status, it.error) }
        assertEquals(listOf(id), service.list().map { it["id"] })
        assertEquals(true, service.list().single()["restorable"])

        QuarkusTransaction.requiringNew().run { audit.record(null, null, "test.after", "test", null) }
        // As on a new server: neither the table nor the role of the tenant exists.
        pipeline.connect { it.run("DROP TABLE s1.readings"); it.run("DROP SCHEMA s1"); it.run("DROP ROLE $TENANT") }

        service.startRestore(id, null)
        assertThrows(BackupService.BackupRefusedException::class.java) { service.startBackup(null) }
        service.finished().let { assertEquals("SUCCEEDED", it.status, it.error); assertEquals("restore", it.action) }

        assertEquals("2", pipeline.connect { it.first("SELECT count(*) FROM s1.readings") })
        assertEquals(TENANT, pipeline.connect { it.first("SELECT tableowner FROM pg_tables WHERE tablename = 'readings'") })
        val actions = QuarkusTransaction.requiringNew().call { em.createQuery("SELECT e.action FROM AuditEvent e", String::class.java).resultList }
        assertTrue("test.before" in actions && "test.after" !in actions, "$actions")
        assertTrue("system.restore.finished" in actions, "$actions")
        val kept = platform.connect("postgres") { it.all("SELECT datname FROM pg_database WHERE datname LIKE '%\\_before\\_%' AND NOT datallowconn") }
        assertEquals(2, kept.size, "$kept")
        kept.forEach { platform.drop(it) }
        assertEquals(emptyList<String>(), platform.connect("postgres") { it.all("SELECT datname FROM pg_database WHERE datname LIKE '%\\_restore\\_%'") })
    }

    @Test
    fun `dashboards are restored when the backup has them and stay when it does not`() {
        preparePipelineData()
        platform.drop(DASHBOARDS)
        platform.connect("postgres") { it.run("CREATE DATABASE $DASHBOARDS") }
        dashboards.connect { it.run("CREATE TABLE dashboard (title text)"); it.run("INSERT INTO dashboard VALUES ('old')") }
        fun titles() = dashboards.connect { it.all("SELECT title FROM dashboard") }
        fun restore(service: BackupService, id: String) { service.startRestore(id, null); service.finished().let { assertEquals("SUCCEEDED", it.status, it.error) } }

        val without = service().run { startBackup(null).also { finished() } }
        Thread.sleep(1100)
        val service = service(withDashboards = true)
        val with = service.startBackup(null)
        service.finished().let { assertEquals("SUCCEEDED", it.status, it.error) }
        dashboards.connect { it.run("UPDATE dashboard SET title = 'new'") }
        restore(service, without)
        assertEquals(listOf("new"), titles())
        Thread.sleep(1100)
        restore(service, with)
        assertEquals(listOf("old"), titles())
        platform.connect("postgres") { it.all("SELECT datname FROM pg_database WHERE datname LIKE '%\\_before\\_%'") }.forEach { platform.drop(it) }
        platform.drop(DASHBOARDS)
    }

    @Test
    fun `a damaged or foreign backup changes nothing`() {
        preparePipelineData()
        val service = service()
        val id = service.startBackup(null)
        service.finished().let { assertEquals("SUCCEEDED", it.status, it.error) }
        val dump = directory.resolve("backups/$id/pipeline-data.dump")
        Files.write(dump, Files.readAllBytes(dump).also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        service.startRestore(id, null)
        service.finished().let { assertEquals("FAILED", it.status); assertTrue("damaged" in it.error!!, it.error) }
        assertEquals("2", pipeline.connect { it.first("SELECT count(*) FROM s1.readings") })
        assertEquals(emptyList<String>(), platform.connect("postgres") { it.all("SELECT datname FROM pg_database WHERE datname LIKE '%\\_restore\\_%' OR datname LIKE '%\\_before\\_%'") })

        val manifest = directory.resolve("backups/$id/manifest.json")
        Files.writeString(manifest, Files.readString(manifest).replace(Regex("\"schemaVersion\":\"\\d+\""), "\"schemaVersion\":\"1\""))
        assertThrows(BackupService.BackupRefusedException::class.java) { service.startRestore(id, null) }
        assertThrows(NoSuchElementException::class.java) { service.startRestore("../../etc", null) }
        service.delete(id)
        assertEquals(emptyList<Any>(), service.list())
    }

    @Test
    fun `the schedule runs once per day, keeps the wanted number and reports a missed backup`() {
        preparePipelineData()
        val service = service()
        service.saveSchedule(BackupService.Schedule(true, "02:00", "Europe/Berlin", 1))
        val day = Duration.ofDays(1)
        val now = Instant.now()
        assertEquals(false, service.startIfDue(now), "not for a time before the schedule existed")
        assertNull(service.problem(now))
        assertTrue(service.problem(now.plus(Duration.ofHours(26)))!!.contains("did not start"))
        assertTrue(service.startIfDue(now.plus(day)))
        assertEquals(false, service.startIfDue(now.plus(day)), "a second replica does not run it again")
        service.finished().let { assertEquals("SUCCEEDED", it.status, it.error) }
        val first = service.list().single()["id"]
        Thread.sleep(1100)
        assertTrue(service.startIfDue(now.plus(day.multipliedBy(2))))
        service.finished().let { assertEquals("SUCCEEDED", it.status, it.error) }
        assertTrue(service.list().single()["id"] != first)
        assertThrows(IllegalArgumentException::class.java) { service.saveSchedule(BackupService.Schedule(true, "25:00", "UTC", 1)) }
        service.saveSchedule(BackupService.Schedule(false, "02:00", "UTC", 1))
    }

    private companion object {
        const val PIPELINE = "it_pipeline"
        const val DASHBOARDS = "it_dashboards"
        const val TENANT = "tenant_backup_test"
    }
}
