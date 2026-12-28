package com.dataturntable.connectors.lakehouse

import com.dataturntable.json.JsonObjectMappers
import org.apache.iceberg.Schema
import org.apache.iceberg.data.GenericRecord
import org.apache.iceberg.data.Record
import org.apache.iceberg.data.parquet.GenericParquetReaders
import org.apache.iceberg.data.parquet.GenericParquetWriter
import org.apache.iceberg.inmemory.InMemoryInputFile
import org.apache.iceberg.inmemory.InMemoryOutputFile
import org.apache.iceberg.io.FileAppender
import org.apache.iceberg.mapping.MappingUtil
import org.apache.iceberg.parquet.Parquet
import org.apache.iceberg.parquet.ParquetSchemaUtil
import org.apache.iceberg.types.Type
import org.apache.iceberg.types.Types
import org.apache.parquet.hadoop.ParquetFileReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID

/** Conversion between pipeline records (JSON-like maps) and typed table rows. */
object RecordTypes {
    private val mapper = JsonObjectMappers.create()

    /** The records of a node result: a list of objects, one object, or bare values as `{"value": …}`. */
    fun recordsOf(data: Any?): List<Map<String, Any?>> = when (data) {
        null -> emptyList()
        is List<*> -> data.filterNotNull().map(::recordOf)
        else -> listOf(recordOf(data))
    }

    private fun recordOf(value: Any): Map<String, Any?> =
        if (value is Map<*, *>) value.entries.associate { it.key.toString() to it.value } else mapOf("value" to value)

    fun json(value: Any?): String = mapper.writeValueAsString(value)

    /**
     * Column types for records without a given schema. Every number becomes a double: a sensor
     * that sends 21 now and 21.5 later must not end up in a column that takes only one of them.
     * Exact types need a table that was created by its owner. Nested values become JSON text.
     */
    fun inferType(values: Sequence<Any?>, timestamp: Boolean): Type? {
        val kinds = values.filterNotNull().map {
            when (it) {
                is Boolean -> "boolean"
                is Number -> "number"
                else -> "string"
            }
        }.toSet()
        return when {
            kinds.isEmpty() -> null
            timestamp -> Types.TimestampType.withZone()
            kinds == setOf("boolean") -> Types.BooleanType.get()
            kinds == setOf("number") -> Types.DoubleType.get()
            else -> Types.StringType.get()
        }
    }

    /** Columns in order of first appearance; a field that is null in every record is left out. */
    fun inferColumns(records: List<Map<String, Any?>>, timestampField: String?): Map<String, Type> {
        val names = LinkedHashSet<String>().apply { records.forEach { addAll(it.keys) } }
        return names.mapNotNull { name ->
            inferType(records.asSequence().map { it[name] }, name == timestampField)?.let { name to it }
        }.toMap(LinkedHashMap())
    }

    fun schemaOf(columns: Map<String, Type>): Schema =
        Schema(columns.entries.mapIndexed { i, (name, type) -> Types.NestedField.optional(i + 1, name, type) })

    /** Converts a record to a row of [schema]. Throws [IllegalArgumentException] naming the field that does not fit. */
    fun toRow(schema: Types.StructType, record: Map<String, Any?>): Record {
        val row = GenericRecord.create(schema)
        val known = schema.fields().associateBy { it.name() }
        val unknown = record.filter { it.value != null }.keys - known.keys
        require(unknown.isEmpty()) { "The table has no column ${unknown.joinToString { "'$it'" }}" }
        for (field in schema.fields()) {
            val value = record[field.name()]
            if (value == null) {
                require(field.isOptional) { "Column '${field.name()}' is required, but the record has no value for it" }
                continue
            }
            row.setField(field.name(), convert(field.name(), field.type(), value))
        }
        return row
    }

    private fun convert(name: String, type: Type, value: Any): Any = try {
        when (type.typeId()) {
            Type.TypeID.BOOLEAN -> when (value) {
                is Boolean -> value
                else -> value.toString().lowercase().toBooleanStrict()
            }
            Type.TypeID.INTEGER -> decimal(value).intValueExact()
            Type.TypeID.LONG -> decimal(value).longValueExact()
            Type.TypeID.FLOAT -> decimal(value).toFloat()
            Type.TypeID.DOUBLE -> decimal(value).toDouble()
            Type.TypeID.DECIMAL -> (type as Types.DecimalType).let { t ->
                decimal(value).setScale(t.scale(), RoundingMode.UNNECESSARY).also { require(it.precision() <= t.precision()) }
            }
            Type.TypeID.STRING -> if (value is Map<*, *> || value is Collection<*>) json(value) else value.toString()
            Type.TypeID.UUID -> UUID.fromString(value.toString())
            Type.TypeID.BINARY -> ByteBuffer.wrap(Base64.getDecoder().decode(value.toString()))
            Type.TypeID.FIXED -> Base64.getDecoder().decode(value.toString())
            Type.TypeID.DATE -> value.toString().let { if (it.length > 10) instant(it).atOffset(ZoneOffset.UTC).toLocalDate() else LocalDate.parse(it) }
            Type.TypeID.TIME -> LocalTime.parse(value.toString())
            Type.TypeID.TIMESTAMP -> instant(value).atOffset(ZoneOffset.UTC).let {
                if ((type as Types.TimestampType).shouldAdjustToUTC()) it else it.toLocalDateTime()
            }
            Type.TypeID.STRUCT -> toRow(type.asStructType(), recordOf(value))
            Type.TypeID.LIST -> (value as Collection<*>).map { v -> v?.let { convert(name, type.asListType().elementType(), it) } }
            Type.TypeID.MAP -> (value as Map<*, *>).entries.associate { (k, v) ->
                convert(name, type.asMapType().keyType(), k!!) to v?.let { convert(name, type.asMapType().valueType(), it) }
            }
            else -> throw IllegalArgumentException("column type $type is not supported")
        }
    } catch (e: Exception) {
        val shown = value.toString().take(80)
        throw IllegalArgumentException("Column '$name' ($type) cannot take the value '$shown'", e)
    }

    private fun decimal(value: Any): BigDecimal {
        require(value is Number || value is String) { "not a number" }
        return BigDecimal(value.toString().trim())
    }

    /** ISO-8601 text (UTC when it has no offset), a date, or epoch seconds/milliseconds. */
    fun instant(value: Any): Instant {
        if (value is Instant) return value
        if (value is Number) return value.toLong().let { if (it > 100_000_000_000L) Instant.ofEpochMilli(it) else Instant.ofEpochMilli((value.toDouble() * 1000).toLong()) }
        val text = value.toString().trim().replaceFirst(' ', 'T')
        return try { OffsetDateTime.parse(text).toInstant() } catch (_: DateTimeParseException) {
            try { LocalDateTime.parse(text).toInstant(ZoneOffset.UTC) } catch (_: DateTimeParseException) {
                LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC)
            }
        }
    }

    /** A row as a JSON-compatible value. */
    fun toJson(value: Any?): Any? = when (value) {
        null, is String, is Number, is Boolean -> value
        is Record -> value.struct().fields().associate { it.name() to toJson(value.getField(it.name())) }
        is ByteBuffer -> Base64.getEncoder().encodeToString(ByteArray(value.remaining()).also { value.duplicate().get(it) })
        is ByteArray -> Base64.getEncoder().encodeToString(value)
        is OffsetDateTime -> value.toInstant().toString()
        is Collection<*> -> value.map(::toJson)
        is Map<*, *> -> value.entries.associate { it.key.toString() to toJson(it.value) }
        else -> value.toString()
    }

    fun writeParquet(schema: Schema, rows: List<Record>): ByteArray {
        val out = InMemoryOutputFile("batch.parquet")
        val appender: FileAppender<Record> = Parquet.write(out).schema(schema).named("record")
            .createWriterFunc { s: Schema, m -> GenericParquetWriter.create(s, m) }.overwrite().build()
        appender.use { it.addAll(rows) }
        return out.toByteArray()
    }

    fun readParquet(bytes: ByteArray, maxRecords: Int): List<Map<String, Any?>> {
        val message = ParquetFileReader.open(BytesInputFile(bytes)).use { it.fileMetaData.schema }
        // Files not written by Iceberg have no field ids; columns are then matched by name.
        val schema = if (ParquetSchemaUtil.hasIds(message)) ParquetSchemaUtil.convert(message)
            else ParquetSchemaUtil.convertAndPrune(ParquetSchemaUtil.addFallbackIds(message))
        val read = Parquet.read(InMemoryInputFile(bytes)).project(schema)
            .createReaderFunc { s: Schema, m -> GenericParquetReaders.buildReader(s, m) }
        if (!ParquetSchemaUtil.hasIds(message)) read.withNameMapping(MappingUtil.create(schema))
        val result = ArrayList<Map<String, Any?>>()
        read.build<Record>().use { rows ->
            for (row in rows) {
                require(result.size < maxRecords) { "File has more than $maxRecords records" }
                @Suppress("UNCHECKED_CAST")
                result += toJson(row) as Map<String, Any?>
            }
        }
        return result
    }

    private class BytesInputFile(private val bytes: ByteArray) : org.apache.parquet.io.InputFile {
        override fun getLength() = bytes.size.toLong()
        override fun newStream(): org.apache.parquet.io.SeekableInputStream {
            val stream = InMemoryInputFile(bytes).newStream()
            return object : org.apache.parquet.io.DelegatingSeekableInputStream(stream) {
                override fun getPos() = stream.pos
                override fun seek(newPos: Long) = stream.seek(newPos)
            }
        }
    }
}
