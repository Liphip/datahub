package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.inbox.InboxParser
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * Writes to and reads from real servers: S3-compatible storage (SeaweedFS), the Iceberg REST
 * reference catalog, Trino and PostgreSQL. Repeated writes of a batch are part of every case,
 * because that is what a crash between write and confirmation leads to.
 */
@EnabledIf("com.dataturntable.test.DockerAvailability#available")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LakehouseTargetsTest {
    private class Container(image: String) : GenericContainer<Container>(DockerImageName.parse(image))

    private val network = Network.newNetwork()
    private val storage = Container("chrislusf/seaweedfs:4.59").withNetwork(network).withNetworkAliases("storage").withExposedPorts(8333)
        .withEnv("AWS_ACCESS_KEY_ID", KEY).withEnv("AWS_SECRET_ACCESS_KEY", SECRET).withCommand("server", "-s3", "-ip.bind=0.0.0.0")
        .waitingFor(Wait.forHttp("/").forPort(8333).forStatusCode(403).withStartupTimeout(Duration.ofMinutes(2)))
    private val catalog = Container("apache/iceberg-rest-fixture:1.10.1").withNetwork(network).withNetworkAliases("catalog").withExposedPorts(8181)
        .withEnv(mapOf("CATALOG_WAREHOUSE" to "s3://lake/warehouse", "CATALOG_IO__IMPL" to "org.apache.iceberg.aws.s3.S3FileIO",
            "CATALOG_S3_ENDPOINT" to "http://storage:8333", "CATALOG_S3_PATH__STYLE__ACCESS" to "true",
            "AWS_ACCESS_KEY_ID" to KEY, "AWS_SECRET_ACCESS_KEY" to SECRET, "AWS_REGION" to "us-east-1"))
        .waitingFor(Wait.forHttp("/v1/config").forPort(8181))
    private val postgres = Container("postgres:18").withExposedPorts(5432).withEnv("POSTGRES_PASSWORD", "pw")
        .waitingFor(Wait.forLogMessage(".*ready to accept connections.*", 2))
    private val trino = Container("trinodb/trino:484").withNetwork(network).withExposedPorts(8080)
        .waitingFor(Wait.forLogMessage(".*SERVER STARTED.*", 1).withStartupTimeout(Duration.ofMinutes(4)))

    private val policy = DestinationPolicy(Optional.of(listOf("127.0.0.0/8", "::1/128", "172.16.0.0/12", "192.168.0.0/16", "10.0.0.0/8")))
    private val drivers = Path.of("target/no-drivers")

    private fun s3(vararg extra: Pair<String, Any?>) = mapOf("endpoint" to "http://${storage.host}:${storage.getMappedPort(8333)}", "bucket" to "lake",
        "accessKeyId" to KEY, "secretAccessKey" to SECRET) + extra
    private fun iceberg(table: String, vararg extra: Pair<String, Any?>) = mapOf("catalogUri" to "http://${catalog.host}:${catalog.getMappedPort(8181)}", "table" to table,
        "s3Endpoint" to "http://${storage.host}:${storage.getMappedPort(8333)}", "accessKeyId" to KEY, "secretAccessKey" to SECRET) + extra
    private fun sql(engine: String, container: Container, port: Int, database: String, table: String, vararg extra: Pair<String, Any?>) =
        mapOf("engine" to engine, "host" to container.host, "port" to container.getMappedPort(port), "database" to database, "table" to table, "tls" to false) + extra
    private fun pg(table: String, vararg extra: Pair<String, Any?>) = sql("postgresql", postgres, 5432, "postgres", table, "username" to "postgres", "password" to "pw", *extra)

    private fun batch(vararg records: Map<String, Any?>) = SinkBatch(UUID.randomUUID().toString(), Instant.parse("2026-12-28T10:00:00Z"), records.toList())
    private fun jdbc(statement: String) = DriverManager.getConnection("jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/postgres", "postgres", "pw").use { it.createStatement().use { s -> s.execute(statement) } }

    @BeforeAll
    fun start() {
        // Own threads: those of the common pool may still carry the class loader of an earlier Quarkus test.
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        listOf(storage, catalog, postgres, trino).map { container ->
            Thread { runCatching { container.start() }.onFailure { failures += it } }.apply { contextClassLoader = GenericContainer::class.java.classLoader; start() }
        }.forEach { it.join() }
        failures.firstOrNull()?.let { throw it }
        S3Access.client(s3(), policy).use { c -> c.createBucket { it.bucket("lake") } }
    }

    @AfterAll
    fun stop() {
        listOf(trino, postgres, catalog, storage).forEach { it.stop() }
        network.close()
    }

    @Test
    fun `S3 parquet and jsonl batches are written once and read back`() {
        for (format in listOf("parquet", "jsonl", "csv")) {
            val prefix = "out-$format"
            val config = s3("prefix" to prefix, "format" to format, "minAgeSeconds" to 0, "timestampField" to "at")
            val batch = batch(mapOf("meter" to "m1", "at" to "2026-12-28T09:00:00Z", "value" to 21, "ok" to true), mapOf("meter" to "m2", "value" to 21.5, "tags" to mapOf("room" to "a,b")))
            assertEquals(emptyMap<Int, String>(), S3Sink(config, policy).write(batch))
            S3Sink(config, policy).write(batch)
            S3InboxSource(config, policy).use { source ->
                val item = source.list().single()
                assertEquals("$prefix/date=2026-12-28/${batch.id}.$format", item.ref)
                @Suppress("UNCHECKED_CAST")
                val rows = InboxParser().parse(source.read(item).single(), null, null, null).flatMap { it.payload as List<Map<String, Any?>> }
                assertEquals(listOf("m1", "m2"), rows.map { it["meter"] })
                assertEquals(listOf(21.0, 21.5), rows.map { it["value"].toString().toDouble() })
            }
        }
    }

    @Test
    fun `S3 objects are moved after reading when configured`() {
        val config = s3("prefix" to "moved", "format" to "jsonl", "minAgeSeconds" to 0, "afterRead" to "move")
        S3Sink(config, policy).write(batch(mapOf("a" to 1)))
        S3InboxSource(config, policy).use { source ->
            source.acknowledge(source.list().single())
            assertTrue(source.list().isEmpty())
        }
    }

    @Test
    fun `a managed Iceberg table is created, extended, and a repeated batch is not appended twice`() {
        val config = iceberg("plant.readings", "tableMode" to "manage", "timestampField" to "at", "includeOwnWrites" to true)
        val since = Instant.now().minusSeconds(3600)
        val first = batch(mapOf("meter" to "m1", "at" to "2026-12-27T23:00:00Z", "value" to 21), mapOf("meter" to "m2", "at" to "2026-12-28T01:00:00Z", "value" to 21.5))
        IcebergSink(config, policy).write(first)
        IcebergSink(config, policy).write(first)
        val second = batch(mapOf("meter" to "m3", "at" to "2026-12-28T02:00:00Z", "value" to 7, "unit" to "kWh"), mapOf("meter" to "bad", "at" to "yesterday"))
        val rejected = IcebergSink(config, policy).write(second)
        assertEquals(setOf(1), rejected.keys)
        assertTrue("'at'" in rejected[1]!!, rejected[1])

        IcebergInboxSource(config, policy, since).use { source ->
            val snapshots = source.list()
            assertEquals(2, snapshots.size)
            val rows = snapshots.map { source.read(it).single().records!! }
            assertEquals(setOf("m1", "m2"), rows[0].map { it["meter"] }.toSet())
            assertEquals(listOf<Any?>("m3", "kWh", 7.0), rows[1].single().let { listOf(it["meter"], it["unit"], it["value"]) })
            assertEquals("2026-12-28T02:00:00Z", rows[1].single()["at"])
        }
        IcebergAccess(config, policy).use { access ->
            // Two days in the first batch: two partitions, two files.
            assertEquals("2", access.table().snapshots().first().summary()["added-data-files"])
        }
        IcebergInboxSource(config - "includeOwnWrites", policy, since).use { assertTrue(it.list().isEmpty(), "own writes must not loop back") }
    }

    @Test
    fun `an existing Iceberg table is never changed`() {
        IcebergSink(iceberg("plant.strict", "tableMode" to "manage"), policy).write(batch(mapOf("a" to "x")))
        val config = iceberg("plant.strict")
        val rejected = IcebergSink(config, policy).write(batch(mapOf("a" to "y"), mapOf("a" to "z", "extra" to 1)))
        assertEquals(mapOf(1 to "The table has no column 'extra'"), rejected)
        assertThrows(IllegalStateException::class.java) { IcebergSink(iceberg("plant.missing"), policy).write(batch(mapOf("a" to 1))) }
    }

    @Test
    fun `storage without keys fails instead of using the credentials of this host`() {
        System.setProperty("aws.accessKeyId", KEY); System.setProperty("aws.secretAccessKey", SECRET)
        try {
            val config = iceberg("plant.nokeys", "tableMode" to "manage") - "accessKeyId" - "secretAccessKey"
            val e = assertThrows(Exception::class.java) { IcebergSink(config, policy).write(batch(mapOf("a" to 1))) }
            assertTrue("Status Code: 403" in e.message!!, e.message)
        } finally {
            System.clearProperty("aws.accessKeyId"); System.clearProperty("aws.secretAccessKey")
        }
    }

    @Test
    fun `SQL insert converts types, rejects misfits, and a batch column prevents a second insert`() {
        jdbc("CREATE TABLE readings (id serial, meter text NOT NULL, at timestamptz, value numeric(10,2), n integer, attrs jsonb, batch text)")
        val config = pg("public.readings", "batchColumn" to "batch")
        val batch = batch(
            mapOf("meter" to "m1", "at" to "2026-12-28T09:00:00Z", "value" to 1.25, "n" to 3, "attrs" to mapOf("k" to 1)),
            mapOf("METER" to "m2"), mapOf("meter" to "m3", "n" to 1.5), mapOf("meter\" ) --" to 1))
        val rejected = JdbcSink(config, policy, drivers).write(batch)
        assertEquals(setOf(2, 3), rejected.keys)
        JdbcSink(config, policy, drivers).write(batch)

        val cursor = MemoryCursor()
        val input = pg("public.readings", "cursorColumn" to "id", "maxRowsPerPoll" to 1)
        val seen = mutableListOf<Any?>()
        repeat(3) {
            JdbcInboxSource(input, policy, drivers, cursor).use { source ->
                for (item in source.list()) { source.read(item).single().records!!.mapTo(seen) { it["meter"] }; source.acknowledge(item) }
            }
        }
        assertEquals(listOf<Any?>("m1", "m2"), seen)
    }

    @Test
    fun `an interrupted SQL read is repeated with exactly the same rows`() {
        jdbc("CREATE TABLE events (at timestamptz, name text)")
        jdbc("INSERT INTO events VALUES ('2026-12-28T09:00:00.123456Z', 'a'), ('2026-12-28T09:01:00Z', 'b')")
        val config = pg("events", "cursorColumn" to "at")
        val cursor = MemoryCursor()
        val first = JdbcInboxSource(config, policy, drivers, cursor).use { s -> s.list().single().let { it.key to s.read(it).single().records } }
        jdbc("INSERT INTO events VALUES ('2026-12-28T09:02:00Z', 'c')")
        JdbcInboxSource(config, policy, drivers, cursor).use { source ->
            val item = source.list().single()
            assertEquals(first, item.key to source.read(item).single().records)
            source.acknowledge(item)
            val next = source.list().single()
            assertEquals(listOf<Any?>("c"), source.read(next).single().records!!.map { it["name"] })
        }
    }

    @Test
    fun `Trino takes batches and serves cursor reads`() {
        val config = sql("trino", trino, 8080, "memory/default", "memory.default.readings", "username" to "test")
        JdbcEngines.connect(config, policy, drivers).use { c ->
            c.createStatement().use { it.execute("CREATE TABLE memory.default.readings (id bigint, meter varchar, at timestamp(3) with time zone, value double, batch varchar)") }
        }
        val batch = batch(*(1..250).map { mapOf("id" to it, "meter" to "m$it", "at" to "2026-12-28T09:00:00Z", "value" to it / 2.0) }.toTypedArray())
        val sink = JdbcSink(config + ("batchColumn" to "batch"), policy, drivers)
        assertEquals(emptyMap<Int, String>(), sink.write(batch))
        sink.write(batch)
        JdbcInboxSource(config + ("cursorColumn" to "id") + ("startAt" to "100"), policy, drivers, MemoryCursor()).use { source ->
            val rows = source.read(source.list().single()).single().records!!
            assertEquals(150, rows.size)
            assertEquals("2026-12-28T09:00:00Z", rows.first()["at"])
        }
    }

    private class MemoryCursor : CursorStore {
        private var state: Pair<String?, String?> = null to null
        override fun load() = state
        override fun save(position: String?, pending: String?) { state = position to pending }
    }

    private companion object { const val KEY = "lakekey"; const val SECRET = "lakesecret" }
}
