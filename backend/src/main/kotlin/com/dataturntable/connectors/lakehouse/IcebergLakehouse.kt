package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.inbox.InboxContent
import com.dataturntable.connectors.inbox.InboxItem
import com.dataturntable.connectors.inbox.InboxSource
import com.dataturntable.connectors.inbox.bool
import com.dataturntable.connectors.inbox.int
import com.dataturntable.connectors.inbox.str
import org.apache.iceberg.CatalogProperties
import org.apache.iceberg.DataFile
import org.apache.iceberg.DataFiles
import org.apache.iceberg.MetricsConfig
import org.apache.iceberg.PartitionKey
import org.apache.iceberg.PartitionSpec
import org.apache.iceberg.Schema
import org.apache.iceberg.Table
import org.apache.iceberg.aws.s3.S3FileIO
import org.apache.iceberg.catalog.Catalog
import org.apache.iceberg.catalog.SessionCatalog
import org.apache.iceberg.catalog.TableIdentifier
import org.apache.iceberg.data.IcebergGenerics
import org.apache.iceberg.data.InternalRecordWrapper
import org.apache.iceberg.data.Record
import org.apache.iceberg.data.parquet.GenericParquetWriter
import org.apache.iceberg.exceptions.AlreadyExistsException
import org.apache.iceberg.exceptions.NoSuchTableException
import org.apache.iceberg.io.FileAppender
import org.apache.iceberg.io.FileIO
import org.apache.iceberg.parquet.Parquet
import org.apache.iceberg.rest.HTTPClient
import org.apache.iceberg.rest.RESTSessionCatalog
import org.apache.iceberg.rest.RESTUtil
import org.apache.iceberg.types.TypeUtil
import java.io.Closeable
import java.time.Instant

/**
 * A connection to an Iceberg REST catalog and the S3-compatible storage of its tables.
 *
 * The catalog is a third-party server that also sends client settings. Two of them could turn
 * against this installation and are therefore not followed blindly: the file access class is
 * always S3 (never local files), and the storage endpoint must pass the destination policy.
 * Without keys from the connector or the catalog, requests fail instead of using this host's
 * own cloud credentials.
 */
class IcebergAccess(private val config: Map<String, Any?>, private val policy: DestinationPolicy) : Closeable {
    private val session: RESTSessionCatalog
    val catalog: Catalog
    val identifier: TableIdentifier = TableIdentifier.parse(config.str("table") ?: throw IllegalArgumentException("Iceberg connector has no table"))

    init {
        LakehouseConfig.hosts(ConnectorType.ICEBERG, config).forEach(policy::check)
        val uri = config.str("catalogUri") ?: throw IllegalArgumentException("Iceberg connector has no catalog URI")
        val properties = HashMap<String, String>()
        properties[CatalogProperties.URI] = uri
        config.str("warehouse")?.let { properties[CatalogProperties.WAREHOUSE_LOCATION] = it }
        config.str("s3Endpoint")?.let { properties["s3.endpoint"] = it }
        properties["s3.path-style-access"] = config.bool("pathStyle", config.str("s3Endpoint") != null).toString()
        val region = config.str("region") ?: "us-east-1"
        properties["client.region"] = region
        properties["http-client.type"] = "urlconnection"
        config.str("accessKeyId")?.let { properties["s3.access-key-id"] = it }
        config.str("secretAccessKey")?.let { properties["s3.secret-access-key"] = it }
        when (val auth = config.str("auth") ?: "none") {
            "none" -> properties["rest.auth.type"] = "none"
            "token" -> {
                properties["rest.auth.type"] = "oauth2"
                properties["token"] = config.str("token") ?: throw IllegalArgumentException("Catalog token is missing")
            }
            "oauth2" -> {
                properties["rest.auth.type"] = "oauth2"
                val id = config.str("clientId") ?: throw IllegalArgumentException("Catalog client ID is missing")
                val secret = config.str("clientSecret") ?: throw IllegalArgumentException("Catalog client secret is missing")
                properties["credential"] = "$id:$secret"
                config.str("oauthServerUri")?.let { properties["oauth2-server-uri"] = it }
                config.str("scope")?.let { properties["scope"] = it }
            }
            "sigv4" -> {
                properties["rest.auth.type"] = "sigv4"
                properties["rest.auth.sigv4.delegate-auth-type"] = "none"
                properties["rest.signing-region"] = region
                properties["rest.signing-name"] = config.str("signingName") ?: "glue"
                properties["rest.access-key-id"] = config.str("accessKeyId") ?: throw IllegalArgumentException("Signing needs an access key ID")
                properties["rest.secret-access-key"] = config.str("secretAccessKey") ?: throw IllegalArgumentException("Signing needs a secret access key")
            }
            else -> throw IllegalArgumentException("Unknown catalog authentication '$auth'")
        }
        session = RESTSessionCatalog({ p ->
            HTTPClient.builder(p).uri(p[CatalogProperties.URI]).withHeaders(RESTUtil.configHeaders(p)).build()
        }, { _, p -> fileIo(p) })
        try {
            session.initialize("lakehouse", properties)
            session.properties().let { p -> listOf(CatalogProperties.URI, "oauth2-server-uri").mapNotNull { p[it] }.forEach(::checkUrl) }
            catalog = session.asCatalog(SessionCatalog.SessionContext.createEmpty())
        } catch (e: Exception) {
            runCatching { session.close() }
            throw e
        }
    }

    private fun checkUrl(url: String) {
        if (url.startsWith("http://") || url.startsWith("https://")) policy.check(LakehouseConfig.httpUrl(url).host)
    }

    private fun fileIo(raw: Map<String, String>): FileIO {
        val properties = HashMap(raw)
        // S3 endpoint from the catalog: an internal address must not be reachable through it.
        properties["s3.endpoint"]?.let { policy.check(LakehouseConfig.httpUrl(it).host) }
        properties.remove(CatalogProperties.FILE_IO_IMPL)
        properties.remove("client.credentials-provider")
        properties.remove("client.factory")
        properties.remove("s3.client-factory-impl")
        properties["http-client.type"] = "urlconnection"
        if (properties["s3.access-key-id"].isNullOrEmpty() || properties["s3.secret-access-key"].isNullOrEmpty()) {
            // Placeholder that no storage accepts; credentials the catalog vends per path replace it.
            properties["s3.access-key-id"] = "not-configured"
            properties["s3.secret-access-key"] = "not-configured"
            properties.remove("s3.session-token")
        }
        return S3FileIO().apply { initialize(properties) }
    }

    fun table(): Table = try { catalog.loadTable(identifier) } catch (e: NoSuchTableException) {
        throw IllegalStateException("Table $identifier does not exist in the catalog", e)
    }

    fun tableOrNull(): Table? = try { catalog.loadTable(identifier) } catch (_: NoSuchTableException) { null }

    override fun close() = session.close()
}

/**
 * Appends each batch as one Iceberg snapshot. The snapshot carries the batch id, so a batch
 * whose confirmation was lost is recognised and not appended again. `tableMode=existing`
 * (default) never changes the table; `manage` creates it and adds columns for new fields.
 */
class IcebergSink(private val config: Map<String, Any?>, private val policy: DestinationPolicy) : BatchSink {
    override fun write(batch: SinkBatch): Map<Int, String> = IcebergAccess(config, policy).use { access ->
        val table = if (config.str("tableMode") == "manage") managedTable(access, batch.records) ?: return emptyMap() else access.table()
        if (table.snapshots().any { it.summary()[BATCH_ID] == batch.id }) return rejections(table.schema(), batch.records).first
        val (rejected, rows) = rejections(table.schema(), batch.records)
        if (rows.isEmpty()) return rejected
        val append = table.newAppend().set(BATCH_ID, batch.id)
        dataFiles(table, batch.id, rows).forEach(append::appendFile)
        append.commit()
        rejected
    }

    private fun rejections(schema: Schema, records: List<Map<String, Any?>>): Pair<Map<Int, String>, List<Record>> {
        val rejected = LinkedHashMap<Int, String>()
        val rows = records.mapIndexedNotNull { i, record ->
            try { RecordTypes.toRow(schema.asStruct(), record) } catch (e: IllegalArgumentException) { rejected[i] = e.message!!; null }
        }
        return rejected to rows
    }

    /** One Parquet file per partition the rows fall into. */
    private fun dataFiles(table: Table, batchId: String, rows: List<Record>): List<DataFile> {
        val spec = table.spec()
        val key = PartitionKey(spec, table.schema())
        val wrapper = InternalRecordWrapper(table.schema().asStruct())
        val groups = LinkedHashMap<PartitionKey, MutableList<Record>>()
        for (row in rows) {
            key.partition(wrapper.wrap(row))
            val group = groups[key] ?: ArrayList<Record>().also { groups[key.copy()] = it }
            group += row
        }
        return groups.entries.mapIndexed { n, (partition, records) ->
            val name = "$batchId-$n.parquet"
            val location = if (spec.isPartitioned) table.locationProvider().newDataLocation(spec, partition, name) else table.locationProvider().newDataLocation(name)
            val output = table.io().newOutputFile(location)
            val appender: FileAppender<Record> = Parquet.write(output).forTable(table).metricsConfig(MetricsConfig.forTable(table))
                .createWriterFunc { s: Schema, m -> GenericParquetWriter.create(s, m) }.overwrite().build()
            appender.use { it.addAll(records) }
            DataFiles.builder(spec).withPath(location).withFormat("parquet").withFileSizeInBytes(appender.length())
                .withMetrics(appender.metrics()).withSplitOffsets(appender.splitOffsets())
                .apply { if (spec.isPartitioned) withPartition(partition) }.build()
        }
    }

    private fun managedTable(access: IcebergAccess, records: List<Map<String, Any?>>): Table? {
        val timestampField = config.str("timestampField")
        val columns = RecordTypes.inferColumns(records, timestampField)
        val existing = access.tableOrNull()
        if (existing == null) {
            if (columns.isEmpty()) return null
            val schema = RecordTypes.schemaOf(columns)
            val spec = if (timestampField != null && timestampField in columns) PartitionSpec.builderFor(schema).day(timestampField).build() else PartitionSpec.unpartitioned()
            val namespaces = access.catalog as? org.apache.iceberg.catalog.SupportsNamespaces
            if (namespaces != null && !namespaces.namespaceExists(access.identifier.namespace())) {
                try { namespaces.createNamespace(access.identifier.namespace()) } catch (_: AlreadyExistsException) {}
            }
            return try { access.catalog.createTable(access.identifier, schema, spec) } catch (_: AlreadyExistsException) { access.table() }
        }
        val missing = columns.filterKeys { existing.schema().findField(it) == null }
        if (missing.isNotEmpty()) {
            val update = existing.updateSchema()
            // The parent is given explicitly so that a dot in a name is not read as nesting.
            missing.forEach { (name, type) -> update.addColumn(null, name, type) }
            update.commit()
        }
        return existing
    }

    companion object { const val BATCH_ID = "dataturntable.batch-id" }
}

/**
 * Follows a table: every snapshot that appended data is one inbox item with the records it
 * added. Starts at [since]. Snapshots that rewrite, delete or overwrite data carry no new
 * records in a form that can be passed on and are skipped.
 */
class IcebergInboxSource(private val config: Map<String, Any?>, policy: DestinationPolicy, private val since: Instant) : InboxSource {
    private val access = IcebergAccess(config, policy)
    private val table = access.table()

    override fun list(): List<InboxItem> {
        val from = config.str("since")?.let(RecordTypes::instant) ?: since
        // Only the history of the current state: a branch that was rolled back is not data.
        val current = generateSequence(table.currentSnapshot()) { s -> s.parentId()?.let(table::snapshot) }.toList()
        return current.filter { it.operation() == "append" && !Instant.ofEpochMilli(it.timestampMillis()).isBefore(from) }
            // What this platform wrote itself through the same table is not read back.
            .filter { config.bool("includeOwnWrites", false) || IcebergSink.BATCH_ID !in it.summary() }
            .sortedBy { it.sequenceNumber() }
            .map { InboxItem("snapshot|${it.snapshotId()}", "snapshot ${it.snapshotId()}", null, Instant.ofEpochMilli(it.timestampMillis()), it.snapshotId().toString(),
                mapOf("table" to access.identifier.toString(), "snapshot" to it.snapshotId().toString())) }
    }

    override fun read(item: InboxItem): List<InboxContent> {
        val snapshot = table.snapshot(item.ref.toLong()) ?: throw IllegalStateException("Snapshot ${item.ref} has expired")
        val max = config.int("maxRecordsPerItem", 1_000_000)
        val scan = IcebergGenerics.read(table).let { s -> snapshot.parentId()?.let { s.appendsBetween(it, snapshot.snapshotId()) } ?: s.useSnapshot(snapshot.snapshotId()) }
        val records = ArrayList<Map<String, Any?>>()
        scan.build().use { rows ->
            for (row in rows) {
                if (records.size >= max) return listOf(InboxContent(item.name, null, ByteArray(0), error = "Snapshot has more than maxRecordsPerItem ($max) records"))
                @Suppress("UNCHECKED_CAST")
                records += RecordTypes.toJson(row) as Map<String, Any?>
            }
        }
        return listOf(InboxContent(item.name, null, ByteArray(0), records = records))
    }

    override fun acknowledge(item: InboxItem) {}

    override fun close() = access.close()
}
