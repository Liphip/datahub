package com.dataturntable.connectors.lakehouse

import com.dataturntable.connectors.DestinationPolicy
import com.dataturntable.connectors.inbox.AfterRead
import com.dataturntable.connectors.inbox.InboxContent
import com.dataturntable.connectors.inbox.InboxItem
import com.dataturntable.connectors.inbox.InboxSource
import com.dataturntable.connectors.inbox.bool
import com.dataturntable.connectors.inbox.globMatches
import com.dataturntable.connectors.inbox.int
import com.dataturntable.connectors.inbox.str
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Opens S3-compatible storage with the connector's own keys, never with those of this host. */
object S3Access {
    fun client(config: Map<String, Any?>, policy: DestinationPolicy): S3Client {
        LakehouseConfig.hosts(com.dataturntable.connectors.Connector.ConnectorType.S3, config).forEach(policy::check)
        val key = config.str("accessKeyId") ?: throw IllegalArgumentException("S3 connector needs an access key ID")
        val secret = config.str("secretAccessKey") ?: throw IllegalArgumentException("S3 connector needs a secret access key")
        val credentials = config.str("sessionToken")?.let { AwsSessionCredentials.create(key, secret, it) } ?: AwsBasicCredentials.create(key, secret)
        val endpoint = config.str("endpoint")?.let(LakehouseConfig::httpUrl)
        return S3Client.builder()
            .httpClient(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(10)).socketTimeout(Duration.ofSeconds(60)).build())
            .region(Region.of(config.str("region") ?: "us-east-1"))
            .credentialsProvider(StaticCredentialsProvider.create(credentials))
            // Many S3-compatible servers do not know the checksum headers newer SDKs add by default.
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            .forcePathStyle(config.bool("pathStyle", endpoint != null))
            .apply { endpoint?.let { endpointOverride(it) } }
            .build()
    }

    fun prefix(config: Map<String, Any?>): String = config.str("prefix")?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "$it/" } ?: ""
}

/**
 * Writes each batch as one object named after the batch, so a repeated write replaces the
 * object with the same content. With `partitionByDay` (default) objects lie in `date=YYYY-MM-DD/`
 * folders, the layout Hive-style readers understand.
 */
class S3Sink(private val config: Map<String, Any?>, private val policy: DestinationPolicy) : BatchSink {
    override fun write(batch: SinkBatch): Map<Int, String> {
        val format = config.str("format")?.lowercase() ?: "parquet"
        val rejected = LinkedHashMap<Int, String>()
        val body = when (format) {
            "parquet" -> parquet(batch.records, rejected)
            "jsonl" -> batch.records.joinToString("\n", postfix = "\n") { RecordTypes.json(it) }.toByteArray()
            "csv" -> csv(batch.records)
            else -> throw IllegalArgumentException("Unknown S3 output format '$format'")
        } ?: return rejected
        val day = if (config.bool("partitionByDay", true)) "date=${DAY.format(batch.createdAt.atOffset(ZoneOffset.UTC))}/" else ""
        val key = "${S3Access.prefix(config)}$day${batch.id}.$format"
        S3Access.client(config, policy).use { s3 ->
            s3.putObject({ it.bucket(bucket(config)).key(key).contentType(CONTENT_TYPES[format]) }, RequestBody.fromBytes(body))
        }
        return rejected
    }

    private fun parquet(records: List<Map<String, Any?>>, rejected: MutableMap<Int, String>): ByteArray? {
        val schema = RecordTypes.schemaOf(RecordTypes.inferColumns(records, config.str("timestampField")))
        val rows = records.mapIndexedNotNull { i, record ->
            try { RecordTypes.toRow(schema.asStruct(), record) } catch (e: IllegalArgumentException) { rejected[i] = e.message!!; null }
        }
        return if (rows.isEmpty() || schema.columns().isEmpty()) null else RecordTypes.writeParquet(schema, rows)
    }

    private fun csv(records: List<Map<String, Any?>>): ByteArray {
        val columns = LinkedHashSet<String>().apply { records.forEach { addAll(it.keys) } }.toList()
        fun cell(v: Any?): String {
            val text = when (v) { null -> ""; is Map<*, *>, is Collection<*> -> RecordTypes.json(v); else -> v.toString() }
            return if (text.any { it in ",\"\r\n" }) "\"${text.replace("\"", "\"\"")}\"" else text
        }
        return buildString {
            appendLine(columns.joinToString(",", transform = ::cell))
            records.forEach { r -> appendLine(columns.joinToString(",") { cell(r[it]) }) }
        }.toByteArray()
    }

    companion object {
        private val DAY = DateTimeFormatter.ISO_LOCAL_DATE
        private val CONTENT_TYPES = mapOf("parquet" to "application/vnd.apache.parquet", "jsonl" to "application/x-ndjson", "csv" to "text/csv")
        fun bucket(config: Map<String, Any?>): String = config.str("bucket") ?: throw IllegalArgumentException("S3 connector has no bucket")
    }
}

/** Reads objects below a prefix as inbox items; Parquet, CSV and JSON become records. */
class S3InboxSource(private val config: Map<String, Any?>, policy: DestinationPolicy) : InboxSource {
    private val s3 = S3Access.client(config, policy)
    private val bucket = S3Sink.bucket(config)
    private val prefix = S3Access.prefix(config)
    private val afterRead = AfterRead.parse(config["afterRead"], AfterRead.KEEP)
    private val minAge = config.int("minAgeSeconds", 10).toLong()
    private val maxBytes = config.int("maxObjectBytes", 64 * 1024 * 1024).toLong()

    override fun list(): List<InboxItem> {
        val readyBefore = Instant.now().minusSeconds(minAge)
        return s3.listObjectsV2Paginator { it.bucket(bucket).prefix(prefix) }.contents().asSequence()
            .filter { !it.key().endsWith("/") && !it.key().removePrefix(prefix).startsWith(PROCESSED) }
            .filter { globMatches(config.str("pattern"), it.key().substringAfterLast('/')) }
            .filter { !it.lastModified().isAfter(readyBefore) }
            // An object that is replaced under the same name has another ETag and is read again.
            .map { InboxItem("${it.key()}|${it.eTag().trim('"')}", it.key(), it.size(), it.lastModified(), it.key()) }
            .sortedBy { it.modified }.toList()
    }

    override fun read(item: InboxItem): List<InboxContent> {
        if ((item.size ?: 0) > maxBytes) return listOf(unreadable(item, "Object of ${item.size} bytes is larger than maxObjectBytes ($maxBytes)"))
        val bytes = s3.getObjectAsBytes { it.bucket(bucket).key(item.ref) }.asByteArray()
        val name = item.ref.substringAfterLast('/')
        val isParquet = config.str("format")?.lowercase() == "parquet" || name.endsWith(".parquet", ignoreCase = true)
        if (!isParquet) return listOf(InboxContent(name, null, bytes))
        val records = try { RecordTypes.readParquet(bytes, config.int("maxRecordsPerItem", 1_000_000)) } catch (e: Exception) {
            return listOf(unreadable(item, "Not a readable Parquet file: ${e.message}"))
        }
        return listOf(InboxContent(name, null, ByteArray(0), records = records))
    }

    private fun unreadable(item: InboxItem, reason: String) = InboxContent(item.name, null, ByteArray(0), error = reason)

    override fun acknowledge(item: InboxItem) {
        if (afterRead == AfterRead.KEEP) return
        if (afterRead == AfterRead.MOVE) {
            val target = "$prefix$PROCESSED${item.ref.removePrefix(prefix)}"
            s3.copyObject { it.sourceBucket(bucket).sourceKey(item.ref).destinationBucket(bucket).destinationKey(target) }
        }
        s3.deleteObject { it.bucket(bucket).key(item.ref) }
    }

    override fun close() = s3.close()

    private companion object { const val PROCESSED = ".processed/" }
}
