package com.dataturntable.connectors.lakehouse

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.connectors.ConnectionUnavailableException
import com.dataturntable.connectors.Connector
import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.ConnectorRuntimeService
import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.inbox.int
import com.dataturntable.json.JsonObjectMappers
import com.dataturntable.security.SensitiveDataRedactor
import io.micrometer.core.instrument.Metrics
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Collects the output of pipeline runs for S3, ICEBERG and JDBC connectors and writes it in
 * batches. Lakehouse tables cannot take one commit per record: every commit is a snapshot with
 * its own small files, and concurrent commits to a table reject each other.
 *
 * [accept] stores the records in the metadata database, which completes the delivery from the
 * run's point of view, like the alert outbox. [flush] groups what is waiting into one batch per
 * connector, writes it under the batch id and marks it delivered. If the process dies between
 * those two steps, the same batch is written again and the sink recognises it.
 */
@ApplicationScoped
class ConnectorBatchWriter {
    private val log = Logger.getLogger(ConnectorBatchWriter::class.java)
    private val mapper = JsonObjectMappers.create()

    @Inject lateinit var em: EntityManager
    @Inject lateinit var policy: DestinationPolicy
    @Inject lateinit var roles: RuntimeRoleConfig
    @Inject lateinit var redactor: SensitiveDataRedactor
    // Looked up lazily: the runtime service hands deliveries to this bean.
    @Inject lateinit var runtime: Instance<ConnectorRuntimeService>

    @ConfigProperty(name = "dataturntable.connectors.jdbc.driver-dir", defaultValue = "/opt/dataturntable/jdbc-drivers")
    lateinit var driverDir: String

    /** Records one connector may have waiting. Beyond it runs fail (and keep their input) instead of filling the database. */
    @ConfigProperty(name = "dataturntable.connectors.batch.max-buffered-records", defaultValue = "2000000")
    var maxBuffered: Long = 2_000_000

    @ConfigProperty(name = "dataturntable.connectors.batch.claim-timeout", defaultValue = "15m")
    lateinit var claimTimeout: Duration

    /** How long the keys of delivered records are remembered. */
    @ConfigProperty(name = "dataturntable.connectors.batch.keep-delivered", defaultValue = "7d")
    lateinit var keepDelivered: Duration

    private val waiting = ConcurrentHashMap<UUID, Long>()

    data class Status(val waitingRecords: Long, val oldestWaiting: Instant?, val failedRecords: Long, val lastWritten: Instant?, val attempts: Int, val lastError: String?)

    /** Takes over [data] for [connector]. Repeating a [deliveryKey] has no effect. */
    fun accept(connector: Connector, data: Any?, deliveryKey: String?) {
        val connectorId = connector.id ?: throw IllegalStateException("Connector has no id")
        val records = RecordTypes.recordsOf(data)
        if (records.isEmpty()) return
        waiting[connectorId]?.let {
            if (it >= maxBuffered) throw IllegalStateException("$it records are already waiting for this connector; its target has not accepted data")
        }
        val key = deliveryKey ?: UUID.randomUUID().toString()
        val payload = mapper.writeValueAsString(records)
        try {
            QuarkusTransaction.requiringNew().run {
                if (known(connectorId, key)) return@run
                em.persist(ConnectorDelivery().apply {
                    id = UUID.randomUUID(); this.connectorId = connectorId; this.deliveryKey = key
                    this.payload = payload; this.records = records.size
                })
            }
        } catch (e: Exception) {
            // Another replica executed the same run at the same time and was first.
            if (!QuarkusTransaction.requiringNew().call { known(connectorId, key) }) throw e
        }
    }

    private fun known(connectorId: UUID, key: String): Boolean = em.createQuery(
        "SELECT count(d) FROM ConnectorDelivery d WHERE d.connectorId = :c AND d.deliveryKey = :k", java.lang.Long::class.java)
        .setParameter("c", connectorId).setParameter("k", key).singleResult.toLong() > 0

    @Scheduled(every = "\${dataturntable.connectors.batch.check-interval:5s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun scheduledFlush() {
        if (!roles.ownsPipelineRuntime()) return
        try { flush(Instant.now()) } catch (e: Exception) { log.warn("Writing connector batches failed: ${e.message}", e) }
    }

    /** Opens batches that are due and writes every batch that can be claimed; returns the number written. */
    fun flush(now: Instant, force: Boolean = false): Int {
        openDueBatches(now, force)
        var written = 0
        for (batchId in claimable(now)) if (claim(batchId, now) && writeBatch(batchId)) written++
        return written
    }

    private fun openDueBatches(now: Instant, force: Boolean) {
        val groups = QuarkusTransaction.requiringNew().call {
            em.createQuery("SELECT d.connectorId, min(d.createdAt), sum(d.records) FROM ConnectorDelivery d WHERE d.status = 'BUFFERED' GROUP BY d.connectorId", Array<Any?>::class.java).resultList
        }
        waiting.keys.retainAll(groups.map { it[0] as UUID }.toSet())
        for (group in groups) {
            val connectorId = group[0] as UUID
            waiting[connectorId] = (group[2] as Number).toLong()
            try {
                QuarkusTransaction.requiringNew().run { openBatch(connectorId, now, force) }
            } catch (e: Exception) {
                // Expected only when another replica opened the batch first (unique open_key).
                if (!QuarkusTransaction.requiringNew().call { hasOpenBatch(connectorId) }) log.warn("No batch opened for connector $connectorId: ${e.message}", e)
            }
        }
    }

    private fun hasOpenBatch(connectorId: UUID): Boolean =
        em.createQuery("SELECT count(b) FROM ConnectorDeliveryBatch b WHERE b.openKey = :c", java.lang.Long::class.java).setParameter("c", connectorId).singleResult.toLong() > 0

    private fun openBatch(connectorId: UUID, now: Instant, force: Boolean) {
        if (hasOpenBatch(connectorId)) return
        val connector = em.find(Connector::class.java, connectorId) ?: return
        if (!connector.isActive) return
        val config = usableConfig(connector) ?: return
        val maxRecords = config.int("maxBatchRecords", 10_000).coerceIn(1, 100_000)
        val flushSeconds = config.int("flushSeconds", 60).coerceIn(1, 86_400).toLong()
        val rows = em.createQuery("SELECT d.id, d.records, d.createdAt FROM ConnectorDelivery d WHERE d.connectorId = :c AND d.status = 'BUFFERED' ORDER BY d.createdAt, d.id", Array<Any?>::class.java)
            .setParameter("c", connectorId).setMaxResults(maxRecords).resultList
        if (rows.isEmpty()) return
        val total = rows.sumOf { (it[1] as Number).toInt() }
        if (!force && total < maxRecords && (rows.first()[2] as Instant).isAfter(now.minusSeconds(flushSeconds))) return
        var records = 0
        val chosen = rows.takeWhile { row -> (records == 0 || records + (row[1] as Number).toInt() <= maxRecords).also { if (it) records += (row[1] as Number).toInt() } }
        val batch = ConnectorDeliveryBatch().apply { id = UUID.randomUUID(); this.connectorId = connectorId; openKey = connectorId; this.records = records; createdAt = now
            // Databases round to microseconds, which could put the first attempt after `now`.
            nextAttemptAt = now.truncatedTo(java.time.temporal.ChronoUnit.MILLIS) }
        em.persist(batch)
        em.flush()
        chosen.map { it[0] as UUID }.chunked(1000).forEach { ids ->
            em.createQuery("UPDATE ConnectorDelivery d SET d.batchId = :b WHERE d.id IN :ids").setParameter("b", batch.id).setParameter("ids", ids).executeUpdate()
        }
    }

    private fun claimable(now: Instant): List<UUID> = QuarkusTransaction.requiringNew().call {
        em.createQuery("SELECT b.id FROM ConnectorDeliveryBatch b WHERE b.openKey IS NOT NULL AND b.nextAttemptAt <= :now AND (b.claimedUntil IS NULL OR b.claimedUntil < :now) ORDER BY b.createdAt", UUID::class.java)
            .setParameter("now", now).setMaxResults(50).resultList
    }

    private fun claim(batchId: UUID, now: Instant): Boolean = QuarkusTransaction.requiringNew().call {
        em.createQuery("UPDATE ConnectorDeliveryBatch b SET b.claimedUntil = :until, b.attempts = b.attempts + 1 WHERE b.id = :id AND b.openKey IS NOT NULL AND (b.claimedUntil IS NULL OR b.claimedUntil < :now)")
            .setParameter("until", Instant.now().plus(claimTimeout)).setParameter("id", batchId).setParameter("now", now).executeUpdate() == 1
    }

    /** Null while the connection of the connector is not granted or switched off: the data waits, like for a connector that is switched off. */
    private fun usableConfig(connector: Connector): Map<String, Any?>? = try {
        runtime.get().decryptConfig(connector)
    } catch (_: ConnectionUnavailableException) {
        null
    }

    private class Loaded(val connector: Connector, val config: Map<String, Any?>, val createdAt: Instant, val deliveries: List<ConnectorDelivery>)

    private fun writeBatch(batchId: UUID): Boolean {
        val loaded = QuarkusTransaction.requiringNew().call {
            val batch = em.find(ConnectorDeliveryBatch::class.java, batchId) ?: return@call null
            val connector = em.find(Connector::class.java, batch.connectorId) ?: return@call null
            // Switched off while the batch was waiting: keep the data, do not count an attempt.
            val config = if (connector.isActive) usableConfig(connector) else null
            if (config == null) { batch.claimedUntil = null; batch.attempts--; return@call null }
            Loaded(connector, config, batch.createdAt,
                em.createQuery("SELECT d FROM ConnectorDelivery d WHERE d.batchId = :b AND d.status = 'BUFFERED' ORDER BY d.createdAt, d.id", ConnectorDelivery::class.java).setParameter("b", batchId).resultList)
        } ?: return false
        val type = loaded.connector.connectorType!!.name
        return try {
            // Position of each record: which delivery it came from.
            val owners = ArrayList<ConnectorDelivery>()
            val records = ArrayList<Map<String, Any?>>()
            for (delivery in loaded.deliveries) {
                @Suppress("UNCHECKED_CAST")
                for (record in mapper.readValue(delivery.payload, List::class.java) as List<Map<String, Any?>>) { owners += delivery; records += record }
            }
            val rejected = if (records.isEmpty()) emptyMap() else sink(loaded.connector.connectorType!!, loaded.config).write(SinkBatch(batchId.toString(), loaded.createdAt, records))
            finish(batchId, loaded, owners, records, rejected)
            Metrics.counter("dataturntable.connector.batches", "type", type, "outcome", "written").increment()
            Metrics.counter("dataturntable.connector.batch.records", "type", type, "outcome", "written").increment((records.size - rejected.size).toDouble())
            if (rejected.isNotEmpty()) Metrics.counter("dataturntable.connector.batch.records", "type", type, "outcome", "rejected").increment(rejected.size.toDouble())
            log.infof("Connector %s (%s): wrote %d records, %d rejected", loaded.connector.id, loaded.connector.name, records.size - rejected.size, rejected.size)
            true
        } catch (e: Exception) {
            val reason = redactor.text("${e.javaClass.simpleName}: ${e.message ?: "no message"}".take(2000))
            Metrics.counter("dataturntable.connector.batches", "type", type, "outcome", "failed").increment()
            log.warnf("Connector %s (%s): batch %s not written: %s", loaded.connector.id, loaded.connector.name, batchId, reason)
            QuarkusTransaction.requiringNew().run {
                em.find(ConnectorDeliveryBatch::class.java, batchId)?.apply {
                    lastError = reason
                    claimedUntil = null
                    nextAttemptAt = Instant.now().plusSeconds(minOf(900L, 5L shl minOf(attempts, 8)))
                }
            }
            false
        }
    }

    private fun finish(batchId: UUID, loaded: Loaded, owners: List<ConnectorDelivery>, records: List<Map<String, Any?>>, rejected: Map<Int, String>) = QuarkusTransaction.requiringNew().run {
        val now = Instant.now()
        em.createQuery("UPDATE ConnectorDelivery d SET d.status = 'DELIVERED', d.payload = NULL, d.error = NULL, d.updatedAt = :now WHERE d.batchId = :b AND d.status = 'BUFFERED'")
            .setParameter("now", now).setParameter("b", batchId).executeUpdate()
        // Rejected records stay, apart from the delivery they came with, until someone retries them.
        rejected.entries.groupBy { owners[it.key] }.forEach { (delivery, entries) ->
            em.persist(ConnectorDelivery().apply {
                id = UUID.randomUUID(); connectorId = loaded.connector.id
                deliveryKey = "rejected:$batchId:${delivery.id}"
                status = "FAILED"; payload = mapper.writeValueAsString(entries.map { records[it.key] }); this.records = entries.size
                error = entries.map { it.value }.distinct().take(5).joinToString("; ")
            })
        }
        em.find(ConnectorDeliveryBatch::class.java, batchId)?.apply { openKey = null; claimedUntil = null; lastError = null; finishedAt = now }
    }

    fun sink(type: ConnectorType, config: Map<String, Any?>): BatchSink = when (type) {
        ConnectorType.S3 -> S3Sink(config, policy)
        ConnectorType.ICEBERG -> IcebergSink(config, policy)
        ConnectorType.JDBC -> JdbcSink(config, policy, Path.of(driverDir))
        else -> throw IllegalArgumentException("$type is not a batching connector")
    }

    /** Opens the target without changing it; returns what was found. */
    fun test(type: ConnectorType, config: Map<String, Any?>): String = when (type) {
        ConnectorType.S3 -> S3Access.client(config, policy).use { s3 ->
            s3.listObjectsV2 { it.bucket(S3Sink.bucket(config)).prefix(S3Access.prefix(config)).maxKeys(1) }
            "Connected to bucket ${S3Sink.bucket(config)}"
        }
        ConnectorType.ICEBERG -> IcebergAccess(config, policy).use { access ->
            access.tableOrNull()?.let { "Connected: ${access.identifier} has ${it.schema().columns().size} columns" }
                ?: if (config["tableMode"] == "manage") "Connected: ${access.identifier} will be created with the first batch"
                else throw IllegalStateException("Connected, but table ${access.identifier} does not exist")
        }
        ConnectorType.JDBC -> JdbcEngines.connect(config, policy, Path.of(driverDir)).use { c ->
            val table = JdbcEngines.quoted(c, config["table"]?.toString() ?: throw IllegalArgumentException("SQL connector has no table"))
            c.createStatement().use { s -> s.executeQuery("SELECT * FROM $table WHERE 1 = 0").use { "Connected: ${config["table"]} has ${it.metaData.columnCount} columns" } }
        }
        else -> throw IllegalArgumentException("$type is not a batching connector")
    }

    fun status(connectorId: UUID): Status {
        val buffered = em.createQuery("SELECT sum(d.records), min(d.createdAt) FROM ConnectorDelivery d WHERE d.connectorId = :c AND d.status = 'BUFFERED'", Array<Any?>::class.java).setParameter("c", connectorId).singleResult
        val failed = em.createQuery("SELECT sum(d.records) FROM ConnectorDelivery d WHERE d.connectorId = :c AND d.status = 'FAILED'", java.lang.Long::class.java).setParameter("c", connectorId).singleResult as java.lang.Long?
        val open = em.createQuery("SELECT b FROM ConnectorDeliveryBatch b WHERE b.openKey = :c", ConnectorDeliveryBatch::class.java).setParameter("c", connectorId).resultList.firstOrNull()
        val last = em.createQuery("SELECT max(b.finishedAt) FROM ConnectorDeliveryBatch b WHERE b.connectorId = :c", Instant::class.java).setParameter("c", connectorId).singleResult
        return Status((buffered[0] as Number?)?.toLong() ?: 0, buffered[1] as Instant?, failed?.toLong() ?: 0, last, open?.attempts ?: 0, open?.lastError)
    }

    fun failed(connectorId: UUID, limit: Int): List<ConnectorDelivery> =
        em.createQuery("SELECT d FROM ConnectorDelivery d WHERE d.connectorId = :c AND d.status = 'FAILED' ORDER BY d.createdAt DESC", ConnectorDelivery::class.java)
            .setParameter("c", connectorId).setMaxResults(limit).resultList

    /** Puts rejected records back into the queue; returns the number of deliveries. */
    fun retryFailed(connectorId: UUID): Int = QuarkusTransaction.requiringNew().call {
        em.createQuery("UPDATE ConnectorDelivery d SET d.status = 'BUFFERED', d.batchId = NULL, d.error = NULL, d.updatedAt = :now WHERE d.connectorId = :c AND d.status = 'FAILED'")
            .setParameter("now", Instant.now()).setParameter("c", connectorId).executeUpdate()
    }

    fun discardFailed(connectorId: UUID): Int = QuarkusTransaction.requiringNew().call {
        em.createQuery("DELETE FROM ConnectorDelivery d WHERE d.connectorId = :c AND d.status = 'FAILED'").setParameter("c", connectorId).executeUpdate()
    }

    @Scheduled(every = "1h", delayed = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun cleanup() {
        if (!roles.ownsPipelineRuntime()) return
        val before = Instant.now().minus(keepDelivered)
        QuarkusTransaction.requiringNew().run {
            em.createQuery("DELETE FROM ConnectorDelivery d WHERE d.status = 'DELIVERED' AND d.updatedAt < :t").setParameter("t", before).executeUpdate()
            em.createQuery("DELETE FROM ConnectorDeliveryBatch b WHERE b.openKey IS NULL AND b.finishedAt < :t").setParameter("t", before).executeUpdate()
        }
    }

    /** Read position of a JDBC input, kept in the metadata database. */
    fun cursorStore(connectorId: UUID): CursorStore = object : CursorStore {
        override fun load(): Pair<String?, String?> = QuarkusTransaction.requiringNew().call {
            em.find(ConnectorCursor::class.java, connectorId).let { it?.position to it?.pending }
        }
        override fun save(position: String?, pending: String?) = QuarkusTransaction.requiringNew().run {
            val row = em.find(ConnectorCursor::class.java, connectorId) ?: ConnectorCursor().also { it.connectorId = connectorId; em.persist(it) }
            row.position = position; row.pending = pending; row.updatedAt = Instant.now()
        }
    }
}
