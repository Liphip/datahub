package com.dataturntable.connectors

import com.dataturntable.connectors.Connector.ConnectorType
import com.dataturntable.connectors.Connector.Direction
import com.dataturntable.connectors.lakehouse.BATCH_TYPES
import com.dataturntable.connectors.lakehouse.LakehouseConfig
import jakarta.enterprise.context.ApplicationScoped
import java.net.URI

/** Checks addresses and type-specific settings when a connector or a connection is saved (see [DestinationPolicy]). */
@ApplicationScoped
class ConnectorDestinations(private val destinationPolicy: DestinationPolicy) {
    /** A user-facing reason to refuse [config], or null. */
    fun error(type: ConnectorType, direction: Direction?, config: Map<String, Any?>): String? {
        fun text(key: String) = config[key]?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val hosts = when (type) {
            ConnectorType.REST, ConnectorType.WEBSOCKET -> {
                val rawUrl = listOf("url", "endpoint", "baseUrl", "websocketUrl").firstNotNullOfOrNull(::text) ?: return null
                val uri = try { URI(rawUrl) } catch (_: Exception) { return "Connector destination must be a valid URL" }
                if (uri.scheme !in setOf("http", "https", "ws", "wss") || uri.host.isNullOrBlank() || uri.userInfo != null) {
                    return "Connector destination must be an absolute HTTP or WebSocket URL without credentials"
                }
                listOf(uri.host)
            }
            ConnectorType.FTP, ConnectorType.SFTP, ConnectorType.EMAIL -> listOfNotNull(text("host"))
            in BATCH_TYPES -> {
                LakehouseConfig.validationError(type, direction, config)?.let { return it }
                LakehouseConfig.hosts(type, config)
            }
            else -> emptyList()
        }
        return try {
            hosts.forEach(destinationPolicy::check)
            null
        } catch (e: DestinationPolicy.ProhibitedDestinationException) {
            e.message
        }
    }
}
