package com.dataturntable.connectors.websocket

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.connectors.ConnectionUnavailableException
import com.dataturntable.connectors.Connector
import com.dataturntable.connectors.ConnectorLeaseService
import com.dataturntable.connectors.ConnectorMetrics
import com.dataturntable.connectors.ConnectorSecretReferenceResolver
import com.dataturntable.pipeline.Pipeline
import com.dataturntable.pipeline.TriggerType
import com.dataturntable.security.EncryptionUtils
import com.dataturntable.security.SensitiveDataRedactor
import com.dataturntable.engine.PipelineRunQueue
import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.runtime.StartupEvent
import io.quarkus.runtime.ShutdownEvent
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * WebSocketConnectionManager manages persistent WebSocket INPUT connections and handles
 * one-shot sends for WebSocket OUTPUT connectors.
 *
 * INPUT: Connects to external WebSocket servers and routes incoming messages to
 *        matching pipelines via Kafka (same pattern as MqttConnectionManager).
 *
 * OUTPUT: For each send, creates a temporary WebSocket connection, sends the payload,
 *         and closes. Reuses an existing INPUT connection if one exists for the same URL.
 */
@ApplicationScoped
/**
 * Defines the class `WebSocketConnectionManager`, the contract implemented by this source unit.
 */
class WebSocketConnectionManager {

    private val LOG = Logger.getLogger(WebSocketConnectionManager::class.java)
    private val objectMapper = com.dataturntable.json.JsonObjectMappers.create()
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    @Inject
    lateinit var wsMessageRouter: WebSocketMessageRouter

    @Inject
    lateinit var connectorMetrics: ConnectorMetrics

    @Inject
    lateinit var runtimeRoleConfig: RuntimeRoleConfig

    @Inject
    lateinit var connectorLeaseService: ConnectorLeaseService

    @Inject
    lateinit var redactor: SensitiveDataRedactor

    @Inject
    lateinit var destinationPolicy: com.dataturntable.connectors.DestinationPolicy

    @ConfigProperty(name = "dataturntable.connectors.lease.reconcile-interval-seconds", defaultValue = "10")
    var leaseReconcileIntervalSeconds: Long = 20

    /** connectorId → active WebSocket connection */
    private val connections = ConcurrentHashMap<UUID, WebSocket>()

    private data class ConnectionSettings(val fencingToken: Long, val config: Map<String, Any?>)

    /** What each open socket was connected with; compared on every lease check. Holds credentials, so never log it. */
    private val connectedWith = ConcurrentHashMap<UUID, ConnectionSettings>()

    /** Pings sent since the peer last answered one. */
    private val unansweredPings = ConcurrentHashMap<UUID, Int>()

    /** connectorId → last connection error */
    private val connectionErrors = ConcurrentHashMap<UUID, String>()

    /** connectorId → time of last received message */
    private val lastMessageTimes = ConcurrentHashMap<UUID, Instant>()

    /** Fencing generation captured by each live inbound connection. */
    private val leaseTokens = ConcurrentHashMap<UUID, Long>()

    private val reconcileExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var reconcileTask: ScheduledFuture<*>? = null

    // ── Status info ───────────────────────────────────────────────────────────

    /**
     * Defines the class `WebSocketClientInfo`, the contract implemented by this source unit.
     */
    data class WebSocketClientInfo(
        val connected: Boolean,
        val lastMessageAt: Instant?,
        val lastError: String?,
    )

    /**
     * Retrieves or enumerates the requested state.
     */
    fun getClientInfo(connectorId: UUID): WebSocketClientInfo {
        val ws = connections[connectorId]
        return WebSocketClientInfo(
            connected = ws != null && !ws.isInputClosed,
            lastMessageAt = lastMessageTimes[connectorId],
            lastError = connectionErrors[connectorId],
        )
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    fun onStart(@Observes event: StartupEvent) {
        if (!runtimeRoleConfig.ownsIngestRuntime()) {
            LOG.infof("WebSocketConnectionManager startup skipped for runtime role %s", runtimeRoleConfig.role)
            return
        }
        LOG.info("WebSocketConnectionManager starting — connecting WebSocket INPUT connectors")
        refreshAll()
        reconcileTask?.cancel(false)
        reconcileTask = reconcileExecutor.scheduleAtFixedRate(
            { refreshAll() },
            leaseReconcileIntervalSeconds.coerceAtLeast(5),
            leaseReconcileIntervalSeconds.coerceAtLeast(5),
            TimeUnit.SECONDS
        )
    }

    /**
     * Implements `onStop` for this source unit.
     */
    fun onStop(@Observes event: ShutdownEvent) {
        if (!runtimeRoleConfig.ownsIngestRuntime()) return
        LOG.info("WebSocketConnectionManager shutting down")
        connections.forEach { (id, ws) ->
            try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown").get(2, TimeUnit.SECONDS) } catch (_: Exception) {}
            LOG.infof("Closed WebSocket connection for connector %s", id)
        }
        connections.clear()
        reconcileTask?.cancel(false)
        reconcileExecutor.shutdownNow()
        connectorLeaseService.releaseAllOwned()
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Implements `refreshAll` for this source unit.
     */
    fun refreshAll() {
        if (!runtimeRoleConfig.ownsIngestRuntime()) return // connections live on ingest replicas only
        try {
            val connectorIds = wsMessageRouter.findAllActiveWebSocketInputConnectors()
            val ownedConnectorIds = mutableSetOf<UUID>()
            for (connectorId in connectorIds) {
                try {
                    val claim = connectorLeaseService.acquireOrRenew(connectorId)
                    if (claim == null) {
                        disconnectConnector(connectorId, releaseLease = false)
                        continue
                    }
                    ownedConnectorIds += connectorId
                    leaseTokens[connectorId] = claim.fencingToken
                    connectConnector(connectorId, claim.fencingToken)
                } catch (e: Exception) {
                    if (e is ConnectionUnavailableException) ownedConnectorIds -= connectorId
                    LOG.errorf("Failed to connect WebSocket connector %s: %s", connectorId, redactor.text(e.message))
                }
            }
            // Disconnect connectors no longer active or no longer leased here
            connections.keys.filter { it !in ownedConnectorIds }.forEach { disconnectConnector(it) }
        } catch (e: Exception) {
            LOG.errorf("WebSocket refreshAll failed: %s", redactor.text(e.message))
        }
    }

    /**
     * Implements `refreshConnector` for this source unit.
     */
    fun refreshConnector(connectorId: UUID) {
        if (!runtimeRoleConfig.ownsIngestRuntime()) return // connections live on ingest replicas only
        try {
            val (connector, _) = wsMessageRouter.resolveConnectorConfig(connectorId) ?: run {
                disconnectConnector(connectorId)
                return
            }
            val claim = if (connector.direction == Connector.Direction.INPUT && connector.isActive) connectorLeaseService.acquireOrRenew(connectorId) else null
            if (claim != null) {
                leaseTokens[connectorId] = claim.fencingToken
                connectConnector(connectorId, claim.fencingToken)
            } else {
                disconnectConnector(connectorId)
            }
        } catch (e: Exception) {
            if (e is ConnectionUnavailableException) disconnectConnector(connectorId)
            LOG.errorf("Failed to refresh WebSocket connector %s: %s", connectorId, redactor.text(e.message))
        }
    }

    /**
     * Removes, stops, or releases the requested state.
     */
    fun disconnectConnector(connectorId: UUID, releaseLease: Boolean = true) {
        connections.remove(connectorId)?.let { ws ->
            try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "disconnected").get(2, TimeUnit.SECONDS) } catch (_: Exception) {}
            LOG.infof("Disconnected WebSocket connector %s", connectorId)
        }
        connectedWith.remove(connectorId)
        unansweredPings.remove(connectorId)
        leaseTokens.remove(connectorId)
        if (releaseLease) {
            connectorLeaseService.release(connectorId)
        }
    }

    /**
     * Send a JSON payload to a WebSocket OUTPUT connector.
     * Opens a connection for this message.
     */
    fun send(connectorId: UUID, decryptedConfig: Map<String, Any?>, payloadJson: String) {
        val startedAt = System.nanoTime()
        val url = buildWsUrl(decryptedConfig)
            ?: run { LOG.warnf("WebSocket OUTPUT connector %s has no URL", connectorId); return }

        // Always a connection of its own: open ones belong to other connectors, also of other tenants.
        val done = CompletableFuture<Void>()
        val listener = object : WebSocket.Listener {
            override fun onOpen(ws: WebSocket) {
                ws.sendText(payloadJson, true).whenComplete { _, err ->
                    if (err != null) done.completeExceptionally(err)
                    else {
                        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done")
                        done.complete(null)
                    }
                }
            }
            override fun onError(ws: WebSocket, error: Throwable) {
                done.completeExceptionally(error)
            }
        }
        try {
            httpClient.newWebSocketBuilder()
                .apply {
                    val token = decryptedConfig["authToken"]?.toString()
                    if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
                }
                .buildAsync(URI.create(url).also { u -> u.host?.let(destinationPolicy::check) }, listener)
                .get(15, TimeUnit.SECONDS)
            done.get(10, TimeUnit.SECONDS)
            connectorMetrics.recordOperation("WEBSOCKET", "OUTPUT", "send", "success", startedAt)
            LOG.infof("WebSocket OUTPUT: sent %d bytes to %s for connector %s", payloadJson.length, redactor.text(url), connectorId)
            LOG.infof(
                "event=connector_send component=websocket connector_id=%s connector_type=websocket direction=output outcome=success bytes=%d",
                connectorId,
                payloadJson.length
            )
        } catch (e: Exception) {
            connectorMetrics.recordOperation("WEBSOCKET", "OUTPUT", "send", "failure", startedAt)
            LOG.errorf("WebSocket OUTPUT send failed for connector %s to %s: %s", connectorId, redactor.text(url), redactor.text(e.message))
            throw RuntimeException("WebSocket send failed: ${e.message}", e)
        }
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun connectConnector(connectorId: UUID, fencingToken: Long) {
        val (connector, config) = wsMessageRouter.resolveConnectorConfig(connectorId) ?: return
        val url = buildWsUrl(config)
            ?: run { LOG.warnf("WebSocket connector %s has no URL — skipping", connectorId); return }

        // Called on every lease check: a live connection with the same settings stays as it is.
        val settings = ConnectionSettings(fencingToken, config)
        val open = connections[connectorId]
        if (open != null && !open.isInputClosed && !open.isOutputClosed && connectedWith[connectorId] == settings) {
            val unanswered = unansweredPings.merge(connectorId, 1, Int::plus) ?: 1
            if (unanswered <= MAX_UNANSWERED_PINGS) {
                open.sendPing(ByteBuffer.allocate(0))
                return
            }
            LOG.warnf("WebSocket connector %s: the peer no longer answers, reconnecting", connectorId)
        }

        // Replace only the socket; this caller already holds a fresh lease claim.
        disconnectConnector(connectorId, releaseLease = false)

        val messageBuffer = StringBuilder()
        val listener = object : WebSocket.Listener {
            override fun onOpen(ws: WebSocket) {
                LOG.infof("WebSocket connector %s connected to %s", connectorId, redactor.text(url))
                connectionErrors.remove(connectorId)
                connectorMetrics.connectionCounter("websocket", "success").increment()
                LOG.infof(
                    "event=connector_connection component=websocket connector_id=%s connector_type=websocket direction=input outcome=success url=%s",
                    connectorId,
                    redactor.text(url)
                )
                ws.request(1)
            }

            override fun onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                if (!connectorLeaseService.owns(connectorId, fencingToken)) {
                    connectionErrors[connectorId] = "Lease ownership lost"
                    disconnectConnector(connectorId, releaseLease = false)
                    return null
                }
                messageBuffer.append(data)
                if (last) {
                    val msg = messageBuffer.toString()
                    messageBuffer.clear()
                    lastMessageTimes[connectorId] = Instant.now()
                    connectorMetrics.messageCounter("websocket", "input", "received").increment()
                    try {
                        wsMessageRouter.routeMessage(connectorId, msg)
                    } catch (e: Exception) {
                        connectorMetrics.messageCounter("websocket", "input", "failed").increment()
                        LOG.errorf("WebSocket connector %s routing failed: %s", connectorId, redactor.text(e.message))
                    }
                }
                ws.request(1)
                return null
            }

            override fun onBinary(ws: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
                ws.request(1)
                return null
            }

            override fun onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                // Not the current socket: it was closed on purpose or already replaced.
                if (!connections.remove(connectorId, ws)) return null
                LOG.infof("WebSocket connector %s closed (%d: %s) — will attempt reconnect", connectorId, statusCode, reason)
                connectionErrors[connectorId] = "Closed (code $statusCode: $reason)"
                connectorMetrics.connectionCounter("websocket", "closed").increment()
                reconnectSoon(connectorId)
                return null
            }

            override fun onPong(ws: WebSocket, message: ByteBuffer): CompletionStage<*>? {
                unansweredPings.remove(connectorId)
                ws.request(1)
                return null
            }

            override fun onError(ws: WebSocket, error: Throwable) {
                if (!connections.remove(connectorId, ws)) return
                LOG.warnf("WebSocket connector %s error: %s", connectorId, redactor.text(error.message))
                connectionErrors[connectorId] = redactor.text(error.message) ?: "WebSocket error"
                connectorMetrics.connectionCounter("websocket", "failure").increment()
                reconnectSoon(connectorId)
            }
        }

        try {
            val ws = httpClient.newWebSocketBuilder()
                .apply {
                    val token = config["authToken"]?.toString()
                    if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
                }
                .buildAsync(URI.create(url).also { u -> u.host?.let(destinationPolicy::check) }, listener)
                .get(15, TimeUnit.SECONDS)
            connections[connectorId] = ws
            connectedWith[connectorId] = settings
        } catch (e: Exception) {
            connectionErrors[connectorId] = redactor.text(e.message) ?: "Failed to connect"
            connectorMetrics.connectionCounter("websocket", "failure").increment()
            LOG.errorf("WebSocket connector %s failed to connect to %s: %s", connectorId, redactor.text(url), redactor.text(e.message))
            throw e
        }
    }

    /** Goes through [refreshConnector], which leaves a connector alone that was switched off meanwhile. */
    private fun reconnectSoon(connectorId: UUID) {
        runCatching { reconcileExecutor.schedule({ refreshConnector(connectorId) }, 1, TimeUnit.SECONDS) }
    }

    private companion object {
        const val MAX_UNANSWERED_PINGS = 3
    }

    /**
     * Implements `buildWsUrl` for this source unit.
     */
    private fun buildWsUrl(config: Map<String, Any?>): String? {
        val url = config["url"]?.toString()?.trim() ?: return null
        if (url.isBlank()) return null
        val path = config["path"]?.toString()?.trim()?.let { if (it.startsWith("/")) it else "/$it" } ?: ""
        return if (path.isNotBlank() && !url.contains(path)) "$url$path" else url
    }
}

/**
 * Transactional CDI bean for WebSocket message routing (same pattern as MqttMessageRouter).
 */
@ApplicationScoped
class WebSocketMessageRouter {

    private val LOG = Logger.getLogger(WebSocketMessageRouter::class.java)
    private val objectMapper = com.dataturntable.json.JsonObjectMappers.create()

    @Inject
    lateinit var runQueue: PipelineRunQueue


    @Inject
    lateinit var secretReferenceResolver: ConnectorSecretReferenceResolver

    @PersistenceContext
    lateinit var em: EntityManager

    @Transactional
    /**
     * Delivers or routes the named data to its configured destination.
     */
    fun routeMessage(connectorId: UUID, payloadStr: String) {
        val pipelines = findPipelinesUsingConnector(connectorId)
        if (pipelines.isEmpty()) return

        val payload: Any? = try {
            objectMapper.readValue(payloadStr, Any::class.java)
        } catch (_: Exception) { payloadStr }

        for (pipelineId in pipelines) {
            val pipeline = em.find(Pipeline::class.java, pipelineId) ?: continue
            if (!pipeline.isActive) continue

            val runId = runQueue.enqueue(
                pipelineId = pipeline.id!!,
                triggerType = TriggerType.DATA,
                data = mapOf("_connectorId" to connectorId.toString(), "payload" to payload)
            )
            LOG.infof("WebSocket connector %s triggered pipeline %s (run %s)", connectorId, pipeline.id, runId)
        }
    }

    @Transactional
    /**
     * Implements `resolveConnectorConfig` for this source unit.
     */
    fun resolveConnectorConfig(connectorId: UUID): Pair<Connector, Map<String, Any?>>? {
        val connector = em.find(Connector::class.java, connectorId) ?: return null
        val raw = try { EncryptionUtils.decrypt(connector.config) } catch (_: Exception) { connector.config }
        val config = try {
            @Suppress("UNCHECKED_CAST")
            objectMapper.readValue(raw, Map::class.java) as Map<String, Any?>
        } catch (_: Exception) { emptyMap() }
        return connector to secretReferenceResolver.resolve(connector, config)
    }

    @Transactional
    /**
     * Retrieves or enumerates the requested state.
     */
    fun findAllActiveWebSocketInputConnectors(): List<UUID> {
        return em.createQuery(
            "SELECT c.id FROM Connector c WHERE c.connectorType = :type AND c.direction = :dir AND c.isActive = true",
            UUID::class.java
        )
            .setParameter("type", Connector.ConnectorType.WEBSOCKET)
            .setParameter("dir", Connector.Direction.INPUT)
            .resultList
    }

    /**
     * Retrieves or enumerates the requested state.
     */
    private fun findPipelinesUsingConnector(connectorId: UUID): List<UUID> {
        val activePipelines = em.createQuery(
            "SELECT p FROM Pipeline p WHERE p.isActive = true AND p.tenant = (SELECT c.tenant FROM Connector c WHERE c.id = :connector)",
            Pipeline::class.java
        ).setParameter("connector", connectorId).resultList

        return activePipelines.mapNotNull { pipeline ->
            val graph = try {
                @Suppress("UNCHECKED_CAST")
                objectMapper.readValue(pipeline.graphDefinition ?: return@mapNotNull null, Map::class.java) as? Map<String, Any>
            } catch (_: Exception) { null } ?: return@mapNotNull null
            val nodes = graph["nodes"] as? List<*> ?: return@mapNotNull null
            val found = nodes.any { node ->
                val m = node as? Map<*, *> ?: return@any false
                m["type"]?.toString()?.uppercase() == "IMPORT" && m["connectorId"]?.toString() == connectorId.toString()
            }
            if (found) pipeline.id else null
        }
    }
}
