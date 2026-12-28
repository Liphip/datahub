package com.dataturntable.connectors

import com.dataturntable.connectors.Connector.ConnectorType

/**
 * What a connector on a granted connection may set itself, and whether that stays inside the
 * scope of the grant. Everything not listed here comes from the connection only: a tenant that
 * could add, say, a token URL would receive the connection's credentials.
 */
object ConnectionScope {
    private val READING = setOf("pattern", "format", "encoding", "csvDelimiter", "afterRead", "minAgeSeconds",
        "maxItemsPerPoll", "maxRecordsPerItem", "maxObjectBytes", "timeoutSeconds")
    private val WRITING = setOf("timestampField", "partitionByDay", "flushSeconds", "maxBatchRecords")

    private val TENANT_FIELDS: Map<ConnectorType, Set<String>> = mapOf(
        ConnectorType.MQTT to setOf("topic", "mqttTopic", "clientId", "qos"),
        ConnectorType.REST to setOf("path", "method"),
        ConnectorType.WEBSOCKET to setOf("path"),
        ConnectorType.FTP to READING + setOf("path", "processedDir"),
        ConnectorType.SFTP to READING + setOf("path", "processedDir"),
        ConnectorType.EMAIL to READING + setOf("folder", "processedFolder", "content"),
        ConnectorType.S3 to READING + WRITING + "prefix",
        ConnectorType.ICEBERG to READING + WRITING + setOf("table", "tableMode", "since", "includeOwnWrites"),
        ConnectorType.JDBC to READING + WRITING + setOf("table", "batchColumn", "cursorColumn", "startAt", "lagSeconds", "maxRowsPerPoll"),
    )

    /** Types that reach an external system over an endpoint a system administrator can own. */
    val TYPES: Set<ConnectorType> = TENANT_FIELDS.keys

    fun tenantFields(type: ConnectorType): Set<String> = TENANT_FIELDS[type].orEmpty()

    /** Form of a prefix as stored, or the reason why it cannot be one. */
    fun normalizePrefix(type: ConnectorType, raw: String?): String? {
        val prefix = raw?.trim()?.trim('/', '.')?.ifEmpty { null } ?: return null
        require(type != ConnectorType.MQTT || prefix.none { it == '#' || it == '+' }) { "The topic prefix must not contain wildcards" }
        require(prefix.split('/').none { it in setOf("", ".", "..") }) { "The prefix must not contain empty or relative parts" }
        return prefix
    }

    /** The first setting outside [prefix], as a message for the user; null when all are inside. */
    fun violation(type: ConnectorType, prefix: String?, config: Map<String, Any?>): String? {
        if (prefix == null) return null
        fun text(key: String) = config[key]?.toString()?.trim()?.ifEmpty { null }
        val outside = "is outside the granted scope '$prefix'"
        return when (type) {
            // Topics are chosen in the pipeline: checked again for each subscription and message.
            ConnectorType.MQTT -> listOf("topic", "mqttTopic").firstOrNull { key -> text(key)?.let { !topicAllowed(prefix, it) } == true }?.let { "Topic $outside" }
            ConnectorType.REST, ConnectorType.WEBSOCKET, ConnectorType.FTP, ConnectorType.SFTP -> when {
                !pathInside(prefix, text("path")) -> "Path $outside"
                // Relative directories are below the path.
                text("processedDir")?.let { if (it.startsWith("/")) !pathInside(prefix, it) else ".." in it.split('/') } == true -> "Processed directory $outside"
                else -> null
            }
            ConnectorType.S3 -> if (pathInside(prefix, text("prefix"))) null else "Prefix $outside"
            ConnectorType.EMAIL -> when {
                !below(prefix, text("folder") ?: "INBOX", '/', '.') -> "Folder $outside"
                text("afterRead").equals("move", ignoreCase = true) && !below(prefix, text("processedFolder") ?: "Processed", '/', '.') -> "Processed folder $outside"
                else -> null
            }
            ConnectorType.ICEBERG, ConnectorType.JDBC -> if (below(prefix, text("table").orEmpty(), '.')) null else "Table $outside"
            else -> null
        }
    }

    /** [topic] may be a topic or a subscription filter; a wildcard below the prefix cannot leave it. */
    fun topicAllowed(prefix: String?, topic: String): Boolean = prefix == null || below(prefix, topic, '/')

    private fun below(prefix: String, value: String, vararg separators: Char): Boolean =
        value == prefix || (value.startsWith(prefix) && value[prefix.length] in separators && value.length > prefix.length + 1)

    /** Whole path segments, and nothing a server could resolve to somewhere else. */
    private fun pathInside(prefix: String, raw: String?): Boolean {
        val path = raw?.substringBefore('?')?.substringBefore('#') ?: return false
        if ('\\' in path || ENCODED.containsMatchIn(path)) return false
        val parts = path.trim('/').split('/')
        if (parts.any { it == "" || it == "." || it == ".." }) return false
        val wanted = prefix.split('/')
        return parts.size >= wanted.size && parts.subList(0, wanted.size) == wanted
    }

    private val ENCODED = Regex("%(2e|2f|5c|25)", RegexOption.IGNORE_CASE)
}
