package com.dataturntable.api

import com.dataturntable.connectors.AfterCommit
import com.dataturntable.alert.AlertChannel
import com.dataturntable.alert.AlertRuleConfig
import com.dataturntable.pipeline.Pipeline
import com.dataturntable.pipeline.PipelineVersion
import com.dataturntable.pipeline.PipelineVersionService
import com.dataturntable.pipeline.PipelineRun
import com.dataturntable.pipeline.PipelineRunNodeLog
import com.dataturntable.pipeline.PipelineRunStatus
import com.dataturntable.pipeline.TriggerType
import com.dataturntable.connectors.Connector
import com.dataturntable.connectors.mqtt.MqttConnectionManager
import com.dataturntable.connectors.websocket.WebSocketConnectionManager
import com.dataturntable.engine.PipelineQueueUnavailableException
import com.dataturntable.metadata.EnrichConfig
import com.dataturntable.metadata.SaveMetadataConfig
import com.dataturntable.engine.PipelineRunQueue
import com.dataturntable.module.ModuleType
import com.dataturntable.module.ModuleVersion
import com.dataturntable.auth.User
import com.dataturntable.audit.AuditService
import com.dataturntable.security.SecurityUtils
import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.transaction.Transactional
import jakarta.ws.rs.*
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

@Path("/api/internal/v1/pipelines")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Authenticated
/**
 * Defines the class `PipelineResource`, the contract implemented by this source unit.
 */
class PipelineResource {
    private val objectMapper = com.dataturntable.json.JsonObjectMappers.create()

    companion object {
        /** FR-010: the graph schema versions this backend can currently validate/execute. */
        val SUPPORTED_GRAPH_SCHEMA_VERSIONS = setOf(1)
    }

    @Inject
    lateinit var limits: com.dataturntable.tenant.TenantLimits

    @Inject
    lateinit var pipelineVersions: PipelineVersionService

    @Inject
    lateinit var audit: AuditService

    private fun appendPipelineVersion(pipeline: Pipeline, graph: Any?) {
        val graphJson = objectMapper.writeValueAsString(graph ?: emptyMap<String, Any>())
        val latest = em.createQuery("SELECT COALESCE(MAX(v.version), 0) FROM PipelineVersion v WHERE v.pipeline.id = :pipelineId", java.lang.Integer::class.java)
            .setParameter("pipelineId", pipeline.id)
            .singleResult.toInt()
        PipelineVersion().apply {
            this.pipeline = pipeline
            version = latest + 1
            graphDefinition = graphJson
            schemaVersion = ((graph as? Map<*, *>)?.get("schemaVersion") as? Number)?.toInt() ?: 1
            contentFingerprint = MessageDigest.getInstance("SHA-256").digest(graphJson.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
            persist()
        }
    }

    /**
     * Implements `allowedModuleTypesForNode` for this source unit.
     */
    private fun allowedModuleTypesForNode(nodeType: String): Set<ModuleType> = when (nodeType) {
        "IMPORT" -> setOf(ModuleType.IMPORT, ModuleType.DB_LOAD)
        "EXPORT" -> setOf(ModuleType.EXPORT, ModuleType.DB_SAVE)
        "PROCESSING" -> setOf(ModuleType.PROCESSING)
        "MERGE" -> setOf(ModuleType.MERGE)
        "ALERT" -> setOf(ModuleType.ALERT)
        else -> emptySet()
    }

    @Inject
    lateinit var runQueue: PipelineRunQueue

    @Inject
    lateinit var mqttConnectionManager: MqttConnectionManager

    @Inject
    lateinit var afterCommit: AfterCommit

    @Inject
    lateinit var webSocketConnectionManager: WebSocketConnectionManager

    @Inject
    lateinit var jwt: JsonWebToken

    @PersistenceContext
    lateinit var em: EntityManager

    @ConfigProperty(name = "quarkus.datasource.db-kind", defaultValue = "postgresql")
    lateinit var dbKind: String

    /**
     * Implements `currentUser` for this source unit.
     */
    private fun currentUser(): User? {
        val subject = jwt.subject ?: return null
        val userId = try { UUID.fromString(subject) } catch (_: Exception) { return null }
        return em.find(User::class.java, userId)
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseUuid(value: String, field: String): UUID {
        return try {
            UUID.fromString(value)
        } catch (_: Exception) {
            throw WebApplicationException(Response.status(400).entity(mapOf("error" to "Invalid $field")).build())
        }
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseInstant(value: String, field: String): java.time.Instant {
        return try {
            java.time.Instant.parse(value)
        } catch (_: Exception) {
            throw WebApplicationException(Response.status(400).entity(mapOf("error" to "Invalid $field")).build())
        }
    }

    /**
     * Parses external or persisted input into the required representation.
     */
    private fun parseGraphDefinition(graphDefinition: String?): Any? {
        if (graphDefinition.isNullOrBlank()) return null
        return try {
            objectMapper.readValue(graphDefinition, Map::class.java)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    /** A node's default alert channel must be an active channel of the pipeline's tenant. */
    private fun validateAlertChannel(tenantId: UUID, nodeId: String, channelRef: String?): String? {
        if (channelRef.isNullOrBlank()) return null
        val channelId = runCatching { UUID.fromString(channelRef) }.getOrNull()
            ?: return "Node $nodeId has invalid alertChannel: $channelRef"
        val channel = em.find(AlertChannel::class.java, channelId)
        if (channel == null || channel.tenant?.id != tenantId) return "Node $nodeId references an alert channel outside the tenant"
        return null
    }

    private fun validateGraphDefinition(tenantId: UUID, graphDefinition: Any?): String? {
        if (graphDefinition !is Map<*, *>) return null

        // FR-010: every graph must carry a schemaVersion so a future breaking graph-schema change
        // has a place to branch on and migrate old fixtures. A missing schemaVersion is treated as
        // implicit legacy version 1 (matching appendPipelineVersion's existing fallback) rather
        // than rejected outright — this project has no live production data yet, but existing
        // callers/tests that predate this field still shouldn't break. An explicitly wrong/
        // unsupported version IS rejected, since that's a real signal of an incompatible graph.
        val schemaVersion = (graphDefinition["schemaVersion"] as? Number)?.toInt() ?: 1
        if (schemaVersion !in SUPPORTED_GRAPH_SCHEMA_VERSIONS) {
            return "Graph schemaVersion $schemaVersion is not supported (supported: $SUPPORTED_GRAPH_SCHEMA_VERSIONS)"
        }

        val nodes = graphDefinition["nodes"] as? List<*> ?: return null

        val nodeIds = mutableSetOf<String>()
        val nodeTypes = mutableMapOf<String, String>()

        for (node in nodes) {
            val nodeMap = node as? Map<*, *> ?: continue
            val nodeId = nodeMap["id"]?.toString() ?: "unknown-node"
            nodeIds.add(nodeId)
            val nodeType = (nodeMap["type"] as? String)?.uppercase() ?: continue
            if (nodeType !in setOf("IMPORT", "PROCESSING", "MERGE", "ALERT", "EXPORT")) {
                return "Node $nodeId has unsupported type: $nodeType"
            }
            nodeTypes[nodeId] = nodeType

            val alertRule = nodeMap["alertRule"] as? Map<*, *>
            if (alertRule != null) {
                if (nodeType != "ALERT") return "Node $nodeId: only ALERT nodes can use a built-in alert rule"
                try {
                    AlertRuleConfig.parse(alertRule)
                } catch (e: IllegalArgumentException) {
                    return "Node $nodeId: ${e.message}"
                }
                validateAlertChannel(tenantId, nodeId, nodeMap["alertChannel"]?.toString())?.let { return it }
                continue
            }
            if (nodeType == "ALERT") {
                validateAlertChannel(tenantId, nodeId, nodeMap["alertChannel"]?.toString())?.let { return it }
            }

            (nodeMap["deduplicateBy"])?.let { dedup ->
                if (nodeType != "IMPORT") return "Node $nodeId: only IMPORT nodes can set deduplicateBy"
                val fields = dedup as? List<*> ?: return "Node $nodeId: deduplicateBy must be a list of field names"
                if (fields.any { it !is String || it.isBlank() }) return "Node $nodeId: deduplicateBy must be a list of field names"
            }

            // Built-in metadata nodes: enrichment (PROCESSING) and saving metadata (EXPORT).
            (nodeMap["enrich"] as? Map<*, *>)?.let { enrich ->
                if (nodeType != "PROCESSING" || nodeMap["moduleVersionId"] != null) return "Node $nodeId: only PROCESSING nodes without a module can enrich"
                try { EnrichConfig.parse(enrich) } catch (e: IllegalArgumentException) { return "Node $nodeId: ${e.message}" }
                continue
            }
            (nodeMap["saveMetadata"] as? Map<*, *>)?.let { save ->
                if (nodeType != "EXPORT" || nodeMap["moduleVersionId"] != null) return "Node $nodeId: only EXPORT nodes without a module can save metadata"
                val config = try { SaveMetadataConfig.parse(save) } catch (e: IllegalArgumentException) { return "Node $nodeId: ${e.message}" }
                val types = (listOf(config.typeKey) + config.relations.mapNotNull { it.typeKey }).distinct()
                val known = em.createQuery("SELECT t.typeKey FROM MetadataType t WHERE t.tenantId = :t", String::class.java)
                    .setParameter("t", tenantId).resultList.toSet()
                types.firstOrNull { it !in known }?.let { return "Node $nodeId: unknown metadata type '$it'" }
                continue
            }

            // EXPORT without a module sends the records as they are to its output connector.
            if (nodeType == "EXPORT" && nodeMap["moduleVersionId"] == null) {
                val connectorId = nodeMap["connectorId"] as? String
                    ?: return "Node $nodeId (EXPORT) needs a module, 'Save to metadata' or an output connector"
                val connector = runCatching { UUID.fromString(connectorId) }.getOrNull()
                    ?.let { em.find(Connector::class.java, it) }
                    ?: return "Node $nodeId references missing connector: $connectorId"
                if (connector.tenant?.id != tenantId) return "Node $nodeId references connector from another tenant"
                if (connector.direction?.name != "OUTPUT") {
                    return "Node $nodeId (EXPORT) requires OUTPUT connector direction (found ${connector.direction?.name})"
                }
                continue
            }

            // IMPORT without a module is the built-in pass-through: records flow on as received.
            if (nodeType == "IMPORT" && nodeMap["moduleVersionId"] == null) {
                val connectorId = nodeMap["connectorId"] as? String ?: continue   // HTTP/WebSocket push by pipeline id
                val connector = runCatching { UUID.fromString(connectorId) }.getOrNull()
                    ?.let { em.find(Connector::class.java, it) }
                    ?: return "Node $nodeId references missing connector: $connectorId"
                if (connector.tenant?.id != tenantId) return "Node $nodeId references connector from another tenant"
                if (connector.direction?.name != "INPUT") {
                    return "Node $nodeId (IMPORT) requires INPUT connector direction (found ${connector.direction?.name})"
                }
                continue
            }

            val declaredModuleId = nodeMap["moduleId"] as? String
            val moduleVersionId = nodeMap["moduleVersionId"] as? String
                ?: return "Node $nodeId ($nodeType) requires moduleVersionId"
            val moduleVersionUuid = try {
                UUID.fromString(moduleVersionId)
            } catch (_: Exception) {
                return "Node $nodeId has invalid moduleVersionId: $moduleVersionId"
            }
            val moduleVersion = em.find(ModuleVersion::class.java, moduleVersionUuid)
                ?: return "Node $nodeId references missing module version: $moduleVersionId"
            val module = moduleVersion.module
                ?: return "Node $nodeId references module version without module"
            if (module.tenant?.id != tenantId) {
                return "Node $nodeId references module from another tenant"
            }
            if (declaredModuleId != null) {
                val declaredModuleUuid = try {
                    UUID.fromString(declaredModuleId)
                } catch (_: Exception) {
                    return "Node $nodeId has invalid moduleId: $declaredModuleId"
                }
                if (module.id != declaredModuleUuid) {
                    return "Node $nodeId moduleId does not match moduleVersionId"
                }
            }
            val allowedTypes = allowedModuleTypesForNode(nodeType)
            if (module.moduleType !in allowedTypes) {
                return "Node $nodeId expects one of ${allowedTypes.joinToString("/") { it.name }}, found ${module.moduleType?.name ?: "unknown"}"
            }

            // IMPORT and EXPORT usually use connectors. DB-backed variants do not.
            when (nodeType) {
                "IMPORT", "EXPORT" -> {
                    val requiresConnector = module.moduleType !in setOf(ModuleType.DB_LOAD, ModuleType.DB_SAVE)
                    val connectorId = nodeMap["connectorId"] as? String
                    if (requiresConnector && connectorId == null) {
                        return "Node $nodeId ($nodeType) requires connectorId"
                    }
                    if (!requiresConnector && connectorId == null) {
                        continue
                    }
                    val connectorUuid = try {
                        UUID.fromString(connectorId)
                    } catch (_: Exception) {
                        return "Node $nodeId has invalid connectorId: $connectorId"
                    }
                    val connector = em.find(Connector::class.java, connectorUuid)
                        ?: return "Node $nodeId references missing connector: $connectorId"
                    if (connector.tenant?.id != tenantId) {
                        return "Node $nodeId references connector from another tenant"
                    }
                    val direction = connector.direction?.name
                    if (nodeType == "IMPORT" && direction != "INPUT") {
                        return "Node $nodeId (IMPORT) requires INPUT connector direction (found $direction)"
                    }
                    if (nodeType == "EXPORT" && direction != "OUTPUT") {
                        return "Node $nodeId (EXPORT) requires OUTPUT connector direction (found $direction)"
                    }
                }
                "MERGE" -> {
                    if (nodeMap["connectorId"] != null) {
                        return "Node $nodeId (MERGE) must not have a connector — it only merges data streams"
                    }
                }
            }
        }

        // ── Edge validation ──────────────────────────────────────────────────
        val edges = graphDefinition["edges"] as? List<*> ?: emptyList<Any>()
        val indegree  = nodeIds.associateWith { 0 }.toMutableMap()
        val outdegree = nodeIds.associateWith { 0 }.toMutableMap()
        val adjacency = nodeIds.associateWith { mutableListOf<String>() }.toMutableMap()

        for (edge in edges) {
            val edgeMap = edge as? Map<*, *> ?: continue
            val fromId = edgeMap["source"]?.toString() ?: continue
            val toId   = edgeMap["target"]?.toString() ?: continue
            if (fromId !in nodeIds || toId !in nodeIds) {
                return "Edge $fromId -> $toId references unknown node"
            }
            adjacency[fromId]?.add(toId)
            indegree[toId]  = (indegree[toId] ?: 0) + 1
            outdegree[fromId] = (outdegree[fromId] ?: 0) + 1
        }

        // ── Per-node contract enforcement ────────────────────────────────────
        for (nodeId in nodeIds) {
            val nodeType = nodeTypes[nodeId] ?: continue
            val incoming = indegree[nodeId] ?: 0
            val outgoing = outdegree[nodeId] ?: 0
            when (nodeType) {
                "IMPORT" -> {
                    if (incoming != 0) return "Node $nodeId (IMPORT) cannot have incoming edges"
                    if (outgoing == 0) return "Node $nodeId (IMPORT) must have at least one outgoing edge"
                }
                "PROCESSING" -> {
                    if (incoming != 1) return "Node $nodeId (PROCESSING) must have exactly 1 incoming edge (use MERGE for fan-in)"
                    if (outgoing == 0) return "Node $nodeId (PROCESSING) must have at least one outgoing edge"
                }
                "MERGE" -> {
                    if (incoming < 2) return "Node $nodeId (MERGE) must have at least 2 incoming edges"
                    if (outgoing == 0) return "Node $nodeId (MERGE) must have at least one outgoing edge"
                }
                "ALERT", "EXPORT" -> {
                    if (incoming == 0) return "Node $nodeId ($nodeType) must have at least one incoming edge"
                    if (outgoing != 0) return "Node $nodeId ($nodeType) cannot have outgoing edges (terminal node)"
                }
            }
        }

        // ── Cycle detection (Kahn's algorithm) ───────────────────────────────
        val kahn = indegree.toMutableMap()
        val queue = ArrayDeque(kahn.filterValues { it == 0 }.keys)
        var visited = 0
        while (queue.isNotEmpty()) {
            val nodeId = queue.removeFirst()
            visited++
            adjacency[nodeId].orEmpty().forEach { next ->
                val updated = (kahn[next] ?: 0) - 1
                kahn[next] = updated
                if (updated == 0) queue.add(next)
            }
        }
        if (visited != nodeIds.size) {
            return "Graph contains a cycle — pipelines must be acyclic"
        }

        return null
    }

    /**
     * Implements `pipelineToMap` for this source unit.
     */
    private fun pipelineToMap(p: Pipeline): Map<String, Any?> {
        return mapOf(
            "id" to p.id,
            "tenantId" to p.tenant?.id,
            "name" to p.name,
            "description" to p.description,
            "kafkaConsumerGroup" to p.kafkaConsumerGroup,
            "isActive" to p.isActive,
            "graphDefinition" to parseGraphDefinition(p.graphDefinition),
            "createdAt" to p.createdAt,
            "updatedAt" to p.updatedAt
        )
    }

    /**
     * Implements `latestRunSummary` for this source unit.
     */
    private fun latestRunSummary(pipelineId: UUID): Map<String, Any?> {
        val run = em.createQuery(
            "SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId ORDER BY r.startedAt DESC",
            PipelineRun::class.java
        )
            .setParameter("pipelineId", pipelineId)
            .setMaxResults(1)
            .resultList
            .firstOrNull()

        return if (run == null) {
            emptyMap()
        } else {
            mapOf(
                "latestRunId" to run.id,
                "latestRunStatus" to run.status.name,
                "latestRunStartedAt" to run.startedAt,
                "latestRunTriggerType" to run.triggerType.name
            )
        }
    }

    /**
     * Validates or normalizes input before the caller continues.
     */
    private fun requireTenantAccess(
        user: User,
        tenantId: String,
        ability: String,
        forbiddenMessage: String = "Forbidden",
        insufficientMessage: String = "Insufficient permissions"
    ): Response? {
        if (!SecurityUtils.canAccessTenant(user, tenantId)) {
            return Response.status(403).entity(mapOf("error" to forbiddenMessage)).build()
        }
        if (!SecurityUtils.hasAbility(user, tenantId, ability)) {
            return Response.status(403).entity(mapOf("error" to insufficientMessage)).build()
        }
        return null
    }
    
    @GET
    @Path("/runs")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getTenantRuns(
        @QueryParam("tenantId") tenantId: String,
        @QueryParam("from") from: String?,
        @QueryParam("to") to: String?,
        @QueryParam("limit") limit: Int?,
        @QueryParam("runStatus") runStatus: String?,
        @QueryParam("pipelineId") pipelineId: String?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }

        val fromInstant = try {
            from?.let { parseInstant(it, "from") }
        } catch (e: WebApplicationException) {
            return e.response
        }
        val toInstant = try {
            to?.let { parseInstant(it, "to") }
        } catch (e: WebApplicationException) {
            return e.response
        }
        if (fromInstant != null && toInstant != null && fromInstant.isAfter(toInstant)) {
            return Response.status(400).entity(mapOf("error" to "from must be before to")).build()
        }

        val runStatusEnum = if (runStatus.isNullOrBlank()) {
            null
        } else {
            try {
                com.dataturntable.pipeline.PipelineRunStatus.valueOf(runStatus.uppercase())
            } catch (_: Exception) {
                return Response.status(400).entity(mapOf("error" to "Invalid runStatus")).build()
            }
        }

        val pipelineUuid = if (pipelineId.isNullOrBlank()) {
            null
        } else {
            try {
                parseUuid(pipelineId, "pipelineId")
            } catch (e: WebApplicationException) {
                return e.response
            }
        }

        val maxRows = (limit ?: 50).coerceIn(1, 200)

        val jpql = StringBuilder(
            "SELECT r FROM PipelineRun r JOIN FETCH r.pipeline p WHERE p.tenant.id = :tenantId"
        )
        if (fromInstant != null) jpql.append(" AND r.startedAt >= :from")
        if (toInstant != null) jpql.append(" AND r.startedAt <= :to")
        if (runStatusEnum != null) jpql.append(" AND r.status = :runStatus")
        if (pipelineUuid != null) jpql.append(" AND p.id = :pipelineId")
        jpql.append(" ORDER BY r.startedAt DESC")

        val query = em.createQuery(jpql.toString(), PipelineRun::class.java)
            .setParameter("tenantId", tenantUuid)
            .setMaxResults(maxRows)
        if (fromInstant != null) query.setParameter("from", fromInstant)
        if (toInstant != null) query.setParameter("to", toInstant)
        if (runStatusEnum != null) query.setParameter("runStatus", runStatusEnum)
        if (pipelineUuid != null) query.setParameter("pipelineId", pipelineUuid)

        val runs = query.resultList

        return Response.ok(
            runs.map { run ->
                mapOf(
                    "id" to run.id,
                    "pipelineId" to run.pipeline?.id,
                    "pipelineName" to run.pipeline?.name,
                    "status" to run.status.name,
                    "triggerType" to run.triggerType.name,
                    "startedAt" to run.startedAt,
                    "completedAt" to run.completedAt,
                    "durationMs" to if (run.completedAt != null) java.time.Duration.between(run.startedAt, run.completedAt).toMillis() else null,
                    "errorMessage" to run.errorMessage,
                )
            }
        ).build()
    }

    @GET
    @Path("/runs/summary")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getRunSummary(
        @QueryParam("tenantId") tenantId: String,
        @QueryParam("limit") limit: Int?,
        @QueryParam("sinceHours") sinceHours: Int?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }

        val hours = sinceHours ?: 24
        if (hours !in setOf(1, 24, 168)) {
            return Response.status(400).entity(mapOf("error" to "Invalid sinceHours")).build()
        }

        val bucketSeconds = when (hours) {
            1 -> 10 * 60L
            24 -> 60 * 60L
            else -> 6 * 60 * 60L
        }
        val bucketCount = when (hours) {
            1 -> 6
            24 -> 24
            else -> 28
        }

        val sinceInstant = java.time.Instant.now().minus(java.time.Duration.ofHours(hours.toLong()))
        // No row limit — load all runs in the window for accurate trend buckets and stats.
        // For large deployments this query should be backed by an index on (tenant_id, started_at).
        val runs = em.createQuery(
            "SELECT r FROM PipelineRun r WHERE r.pipeline.tenant.id = :tenantId AND r.startedAt >= :since ORDER BY r.startedAt DESC",
            PipelineRun::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .setParameter("since", sinceInstant)
            .resultList

        val total = runs.size
        val success = runs.count { it.status.name == "SUCCESS" }
        val failed = runs.count { it.status.name == "FAILED" }
        val running = runs.count { it.status.name == "RUNNING" || it.status.name == "PENDING" }
        val completedDurations = runs.mapNotNull { run ->
            if (run.startedAt != null && run.completedAt != null) {
                java.time.Duration.between(run.startedAt, run.completedAt).toMillis()
            } else {
                null
            }
        }
        val avgDurationMs = if (completedDurations.isNotEmpty()) {
            completedDurations.average().toLong()
        } else {
            null
        }
        val successRate = if (total > 0) (success.toDouble() / total) else 0.0

        val buckets = MutableList(bucketCount) { index ->
            mutableMapOf<String, Any>(
                "bucketStart" to sinceInstant.plusSeconds(index.toLong() * bucketSeconds).toString(),
                "totalRuns" to 0,
                "successRuns" to 0,
                "failedRuns" to 0,
                "inFlightRuns" to 0
            )
        }

        runs.forEach { run ->
            val startedAt = run.startedAt ?: return@forEach
            val secondsFromStart = java.time.Duration.between(sinceInstant, startedAt).seconds
            if (secondsFromStart < 0) return@forEach
            val index = (secondsFromStart / bucketSeconds).toInt().coerceIn(0, bucketCount - 1)
            val bucket = buckets[index]
            bucket["totalRuns"] = (bucket["totalRuns"] as Int) + 1
            when (run.status.name) {
                "SUCCESS" -> bucket["successRuns"] = (bucket["successRuns"] as Int) + 1
                "FAILED" -> bucket["failedRuns"] = (bucket["failedRuns"] as Int) + 1
                "RUNNING", "PENDING" -> bucket["inFlightRuns"] = (bucket["inFlightRuns"] as Int) + 1
            }
        }

        return Response.ok(
            mapOf(
                "windowSize" to runs.size,
                "sinceHours" to hours,
                "bucketSeconds" to bucketSeconds,
                "totalRuns" to total,
                "successRuns" to success,
                "failedRuns" to failed,
                "inFlightRuns" to running,
                "successRate" to successRate,
                "avgDurationMs" to avgDurationMs,
                "trendBuckets" to buckets
            )
        ).build()
    }

    /**
     * OPS-07: aggregated run counts per pipeline/hour/status for runs old enough that
     * [com.dataturntable.service.RetentionCleanupService] has already folded their detail rows
     * away — the per-run detail `/runs` gives out is gone past the retention window, but the
     * throughput/failure-rate trend survives here.
     */
    @GET
    @Path("/runs/hourly-stats")
    fun getRunHourlyStats(
        @QueryParam("tenantId") tenantId: String,
        @QueryParam("pipelineId") pipelineId: String,
        @QueryParam("sinceHours") sinceHours: Int?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }
        val pipelineUuid = try {
            parseUuid(pipelineId, "pipelineId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val pipeline = em.find(Pipeline::class.java, pipelineUuid)
        if (pipeline == null || pipeline.tenant?.id != tenantUuid) {
            return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        }

        val hours = (sinceHours ?: (30 * 24)).coerceIn(1, 365 * 24)
        val since = java.time.Instant.now().minus(java.time.Duration.ofHours(hours.toLong()))
        val stats = com.dataturntable.pipeline.PipelineRunHourlyStat.findByPipeline(pipelineUuid, since)

        return Response.ok(
            stats.map { stat ->
                mapOf(
                    "hourBucket" to stat.hourBucket,
                    "status" to stat.status,
                    "runCount" to stat.runCount,
                )
            }
        ).build()
    }

    /**
     * Cross-tenant run summary — returns pipeline stats for every tenant the calling user
     * has a membership in, in a single request.  Used by the global Dashboard overview.
     */
    @GET
    @Path("/runs/summary/all")
    fun getAllTenantRunSummaries(
        @QueryParam("sinceHours") sinceHours: Int?
    ): Response {
        val currentUser = currentUser()
            ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()

        val hours = sinceHours ?: 24
        if (hours !in setOf(1, 24, 168)) {
            return Response.status(400).entity(mapOf("error" to "Invalid sinceHours")).build()
        }

        val bucketSeconds = when (hours) { 1 -> 10 * 60L; 24 -> 60 * 60L; else -> 6 * 60 * 60L }
        val bucketCount   = when (hours) { 1 -> 6;        24 -> 24;       else -> 28              }
        val sinceInstant  = java.time.Instant.now().minus(java.time.Duration.ofHours(hours.toLong()))

        // Collect the tenants this user belongs to (explicit memberships only — no implicit superadmin wildcard)
        val tenantEntries: List<Pair<UUID, String>> = currentUser.activeMemberships()
            .filter { m -> m.tenant?.id?.let { currentUser.hasAbility("pipeline:read", it) } == true }
            .distinctBy { it.tenant?.id }
            .mapNotNull { m ->
                val t  = m.tenant ?: return@mapNotNull null
                val id = t.id    ?: return@mapNotNull null
                id to (t.name ?: "")
            }

        val results = tenantEntries.map { (tenantId, tenantName) ->
            val pipelines = em.createQuery(
                "SELECT p FROM Pipeline p WHERE p.tenant.id = :tenantId",
                Pipeline::class.java
            ).setParameter("tenantId", tenantId).resultList

            val runs = em.createQuery(
                "SELECT r FROM PipelineRun r WHERE r.pipeline.tenant.id = :tenantId AND r.startedAt >= :since ORDER BY r.startedAt DESC",
                PipelineRun::class.java
            )
                .setParameter("tenantId", tenantId)
                .setParameter("since", sinceInstant)
                .setMaxResults(500)
                .resultList

            val total   = runs.size
            val success = runs.count { it.status.name == "SUCCESS" }
            val failed  = runs.count { it.status.name == "FAILED" }
            val running = runs.count { it.status.name == "RUNNING" || it.status.name == "PENDING" }

            val durations = runs.mapNotNull { r ->
                if (r.startedAt != null && r.completedAt != null)
                    java.time.Duration.between(r.startedAt, r.completedAt).toMillis()
                else null
            }
            val avgDurationMs  = if (durations.isNotEmpty()) durations.average().toLong() else null
            val successRate    = if (total > 0) success.toDouble() / total else 0.0

            val buckets = MutableList(bucketCount) { i ->
                mutableMapOf<String, Any>(
                    "bucketStart" to sinceInstant.plusSeconds(i.toLong() * bucketSeconds).toString(),
                    "totalRuns" to 0, "successRuns" to 0, "failedRuns" to 0, "inFlightRuns" to 0
                )
            }
            runs.forEach { r ->
                val at  = r.startedAt ?: return@forEach
                val sec = java.time.Duration.between(sinceInstant, at).seconds
                if (sec < 0) return@forEach
                val idx = (sec / bucketSeconds).toInt().coerceIn(0, bucketCount - 1)
                val b   = buckets[idx]
                b["totalRuns"] = (b["totalRuns"] as Int) + 1
                when (r.status.name) {
                    "SUCCESS"          -> b["successRuns"]  = (b["successRuns"]  as Int) + 1
                    "FAILED"           -> b["failedRuns"]   = (b["failedRuns"]   as Int) + 1
                    "RUNNING","PENDING"-> b["inFlightRuns"] = (b["inFlightRuns"] as Int) + 1
                }
            }

            mapOf(
                "tenantId"            to tenantId.toString(),
                "tenantName"          to tenantName,
                "pipelineCount"       to pipelines.size,
                "activePipelineCount" to pipelines.count { it.isActive },
                "sinceHours"          to hours,
                "bucketSeconds"       to bucketSeconds,
                "totalRuns"           to total,
                "successRuns"         to success,
                "failedRuns"          to failed,
                "inFlightRuns"        to running,
                "successRate"         to successRate,
                "avgDurationMs"       to avgDurationMs,
                "trendBuckets"        to buckets
            )
        }

        return Response.ok(results).build()
    }

    @GET
    @Path("/{id}/runs/summary")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getPipelineRunSummary(
        @PathParam("id") id: String,
        @QueryParam("sinceHours") sinceHours: Int?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid pipeline id")).build()
        }
        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }

        val hours = sinceHours ?: 24
        if (hours !in setOf(1, 24, 168)) {
            return Response.status(400).entity(mapOf("error" to "Invalid sinceHours"))
                .build()
        }

        val bucketSeconds = when (hours) {
            1 -> 10 * 60L
            24 -> 60 * 60L
            else -> 6 * 60 * 60L
        }
        val bucketCount = when (hours) {
            1 -> 6
            24 -> 24
            else -> 28
        }
        val sinceInstant = java.time.Instant.now().minus(java.time.Duration.ofHours(hours.toLong()))

        val runs = em.createQuery(
            "SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId AND r.startedAt >= :since ORDER BY r.startedAt DESC",
            PipelineRun::class.java
        )
            .setParameter("pipelineId", pipelineId)
            .setParameter("since", sinceInstant)
            .resultList

        val total = runs.size
        val success = runs.count { it.status.name == "SUCCESS" }
        val failed = runs.count { it.status.name == "FAILED" }
        val running = runs.count { it.status.name == "RUNNING" || it.status.name == "PENDING" }
        val completedDurations = runs.mapNotNull { run ->
            if (run.startedAt != null && run.completedAt != null) {
                java.time.Duration.between(run.startedAt, run.completedAt).toMillis()
            } else {
                null
            }
        }
        val avgDurationMs = if (completedDurations.isNotEmpty()) {
            completedDurations.average().toLong()
        } else {
            null
        }
        val successRate = if (total > 0) (success.toDouble() / total) else 0.0

        val buckets = MutableList(bucketCount) { index ->
            mutableMapOf<String, Any>(
                "bucketStart" to sinceInstant.plusSeconds(index.toLong() * bucketSeconds).toString(),
                "totalRuns" to 0,
                "successRuns" to 0,
                "failedRuns" to 0,
                "inFlightRuns" to 0
            )
        }
        runs.forEach { run ->
            val startedAt = run.startedAt ?: return@forEach
            val secondsFromStart = java.time.Duration.between(sinceInstant, startedAt).seconds
            if (secondsFromStart < 0) return@forEach
            val index = (secondsFromStart / bucketSeconds).toInt().coerceIn(0, bucketCount - 1)
            val bucket = buckets[index]
            bucket["totalRuns"] = (bucket["totalRuns"] as Int) + 1
            when (run.status.name) {
                "SUCCESS" -> bucket["successRuns"] = (bucket["successRuns"] as Int) + 1
                "FAILED" -> bucket["failedRuns"] = (bucket["failedRuns"] as Int) + 1
                "RUNNING", "PENDING" -> bucket["inFlightRuns"] = (bucket["inFlightRuns"] as Int) + 1
            }
        }

        return Response.ok(
            mapOf(
                "pipelineId" to pipeline.id,
                "pipelineName" to pipeline.name,
                "sinceHours" to hours,
                "bucketSeconds" to bucketSeconds,
                "totalRuns" to total,
                "successRuns" to success,
                "failedRuns" to failed,
                "inFlightRuns" to running,
                "successRate" to successRate,
                "avgDurationMs" to avgDurationMs,
                "trendBuckets" to buckets
            )
        ).build()
    }

    @GET
    /**
     * Retrieves or enumerates the requested state.
     */
    fun list(
        @QueryParam("tenantId") tenantId: String,
        @QueryParam("includeRunSummary") includeRunSummary: String?,
        @QueryParam("runHealth") runHealth: String?,
        @QueryParam("latestSinceHours") latestSinceHours: Int?,
        @QueryParam("latestFrom") latestFrom: String?,
        @QueryParam("latestTo") latestTo: String?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }

        val pipelines = em.createQuery(
            "SELECT p FROM Pipeline p WHERE p.tenant.id = :tenantId",
            Pipeline::class.java
        )
            .setParameter("tenantId", tenantUuid)
            .resultList
        val withRunSummary = includeRunSummary.equals("true", ignoreCase = true)
        val requestedHealth = runHealth?.uppercase()
        val allowedHealthFilters = setOf("ALL", "PROBLEMATIC", "RUNNING", "FAILED", "HEALTHY")
        if (requestedHealth != null && requestedHealth !in allowedHealthFilters) {
            return Response.status(400).entity(mapOf("error" to "Invalid runHealth")).build()
        }
        if (latestSinceHours != null && latestSinceHours !in setOf(1, 24, 168)) {
            return Response.status(400).entity(mapOf("error" to "Invalid latestSinceHours")).build()
        }
        val latestFromInstant = try {
            latestFrom?.let { parseInstant(it, "latestFrom") }
        } catch (e: WebApplicationException) {
            return e.response
        }
        val latestToInstant = try {
            latestTo?.let { parseInstant(it, "latestTo") }
        } catch (e: WebApplicationException) {
            return e.response
        }
        if (latestFromInstant != null && latestToInstant != null && latestFromInstant.isAfter(latestToInstant)) {
            return Response.status(400).entity(mapOf("error" to "latestFrom must be before latestTo")).build()
        }
        val latestCutoff = latestSinceHours?.let {
            java.time.Instant.now().minus(java.time.Duration.ofHours(it.toLong()))
        }

        /**
         * Defines the class `PipelineListEntry`, the contract implemented by this source unit.
         */
        data class PipelineListEntry(
            val base: Map<String, Any?>,
            val summary: Map<String, Any?>
        )

        val entries = pipelines.map {
            val base = pipelineToMap(it)
            val summary = if (it.id == null) emptyMap() else latestRunSummary(it.id!!)
            PipelineListEntry(base, summary)
        }

        return Response.ok(
            entries
                .filter { entry ->
                    val pipelineMap = entry.summary
                    when (requestedHealth) {
                        null, "", "ALL" -> true
                        "PROBLEMATIC" -> {
                            val status = pipelineMap["latestRunStatus"] as? String
                            status == "FAILED" || status == "RUNNING" || status == "PENDING"
                        }
                        "RUNNING" -> {
                            val status = pipelineMap["latestRunStatus"] as? String
                            status == "RUNNING" || status == "PENDING"
                        }
                        "FAILED" -> (pipelineMap["latestRunStatus"] as? String) == "FAILED"
                        "HEALTHY" -> (pipelineMap["latestRunStatus"] as? String) == "SUCCESS"
                        else -> true
                    }
                }
                .filter { entry ->
                    if (latestCutoff == null) return@filter true
                    val startedAt = entry.summary["latestRunStartedAt"]?.toString() ?: return@filter false
                    val instant = try {
                        java.time.Instant.parse(startedAt)
                    } catch (_: Exception) {
                        return@filter false
                    }
                    !instant.isBefore(latestCutoff)
                }
                .filter { entry ->
                    if (latestFromInstant == null && latestToInstant == null) return@filter true
                    val startedAt = entry.summary["latestRunStartedAt"]?.toString() ?: return@filter false
                    val instant = try {
                        java.time.Instant.parse(startedAt)
                    } catch (_: Exception) {
                        return@filter false
                    }
                    val afterFrom = latestFromInstant?.let { !instant.isBefore(it) } ?: true
                    val beforeTo = latestToInstant?.let { !instant.isAfter(it) } ?: true
                    afterFrom && beforeTo
                }
                .map { entry ->
                    if (withRunSummary) entry.base + entry.summary else entry.base
                }
        ).build()
    }
    
    @POST
    @Transactional
    /**
     * Creates or persists the requested state.
     */
    fun create(@QueryParam("tenantId") tenantIdQuery: String?, request: Map<String, Any>): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val tenantId = tenantIdQuery ?: request["tenantId"] as? String
        val name = request["name"] as? String ?: return Response.status(400).entity(mapOf("error" to "Name is required")).build()

        if (tenantId.isNullOrBlank()) {
            return Response.status(400).entity(mapOf("error" to "tenantId is required")).build()
        }

        val tenantUuid = try {
            parseUuid(tenantId, "tenantId")
        } catch (e: WebApplicationException) {
            return e.response
        }
        requireTenantAccess(currentUser, tenantId, "pipeline:write")?.let { return it }
        val tenant = em.find(com.dataturntable.tenant.Tenant::class.java, tenantUuid)
            ?: return Response.status(400).entity(mapOf("error" to "Tenant not found")).build()

        limits.pipelineProblem(tenant)?.let { return Response.status(409).entity(mapOf("error" to it)).build() }
        val graphDefinition = request["graphDefinition"]
        val graphValidationError = validateGraphDefinition(tenantUuid, graphDefinition)
        if (graphValidationError != null) {
            return Response.status(400).entity(mapOf("error" to graphValidationError)).build()
        }

        val graphDefinitionJson = graphDefinition?.let { objectMapper.writeValueAsString(it) }
        
        val pipeline = Pipeline().apply {
            this.name = name
            this.tenant = tenant
            this.description = request["description"] as? String
            this.kafkaConsumerGroup = "pipeline-${java.util.UUID.randomUUID()}"
            this.isActive = false
            this.graphDefinition = graphDefinitionJson
            this.createdAt = java.time.Instant.now()
            this.updatedAt = java.time.Instant.now()
        }
        pipeline.persist()
        em.flush()
        appendPipelineVersion(pipeline, graphDefinition)
        if (graphDefinition != null) {
            syncConnectorPipelineMap(pipeline.id!!, graphDefinition)
        }
        audit.record(
            currentUser.id,
            tenantUuid,
            "pipeline.created",
            "pipeline",
            pipeline.id.toString(),
            mapOf("outcome" to "succeeded")
        )

        // Refresh routing tables so MQTT/WS subscriptions stay in sync if pipeline is active
        val refreshMqtt = mqttConnectionManager
        val refreshWebSocket = webSocketConnectionManager
        afterCommit.run {
            refreshMqtt.refreshAll()
            refreshWebSocket.refreshAll()
        }

        return Response.status(201).entity(pipelineToMap(pipeline)).build()
    }

    @GET
    @Path("/{id}")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun get(@PathParam("id") id: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            parseUuid(id, "pipeline id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val pipeline = em.find(Pipeline::class.java, pipelineId)
        return if (pipeline != null) {
            val tenantId = pipeline.tenant?.id?.toString()
                ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
            requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }
            // The editor loads and polls the latest run through this endpoint.
            Response.ok(pipelineToMap(pipeline) + latestRunSummary(pipelineId)).build()
        } else {
            Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        }
    }
    
    @DELETE
    @Path("/{id}")
    @Transactional
    /**
     * Removes, stops, or releases the requested state.
     */
    fun delete(@PathParam("id") id: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            parseUuid(id, "pipeline id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val pipeline = em.find(Pipeline::class.java, pipelineId)
        return if (pipeline != null) {
            val tenantId = pipeline.tenant?.id?.toString()
                ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
            requireTenantAccess(currentUser, tenantId, "pipeline:write")?.let { return it }
            pipeline.delete()
            audit.record(
                currentUser.id,
                pipeline.tenant?.id,
                "pipeline.deleted",
                "pipeline",
                pipelineId.toString(),
                mapOf("outcome" to "succeeded")
            )
            // Rebuild routing tables to remove this pipeline's subscriptions
            val refreshMqtt = mqttConnectionManager
            val refreshWebSocket = webSocketConnectionManager
            afterCommit.run {
                refreshMqtt.refreshAll()
                refreshWebSocket.refreshAll()
            }
            Response.noContent().build()
        } else {
            Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        }
    }

    @PATCH
    @Path("/{id}")
    @Transactional
    /**
     * Updates the requested state.
     */
    fun update(@PathParam("id") id: String, request: Map<String, Any>): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            parseUuid(id, "pipeline id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val pipeline = em.find(Pipeline::class.java, pipelineId)
        return if (pipeline != null) {
            val tenantId = pipeline.tenant?.id?.toString()
                ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
            requireTenantAccess(currentUser, tenantId, "pipeline:write")?.let { return it }
            request["name"]?.let { pipeline.name = it as String }
            request["description"]?.let { pipeline.description = it as String }
            request["isActive"]?.let { pipeline.isActive = it as Boolean }

            request["graphDefinition"]?.let {
                val tenantId = pipeline.tenant?.id
                    ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
                val graphValidationError = validateGraphDefinition(tenantId, it)
                if (graphValidationError != null) {
                    return Response.status(400).entity(mapOf("error" to graphValidationError)).build()
                }
                pipeline.graphDefinition = objectMapper.writeValueAsString(it)
                appendPipelineVersion(pipeline, it)
                syncConnectorPipelineMap(pipeline.id!!, it)
            }
            pipeline.updatedAt = java.time.Instant.now()
            pipeline.persist()
            audit.record(
                currentUser.id,
                pipeline.tenant?.id,
                "pipeline.updated",
                "pipeline",
                pipeline.id.toString(),
                mapOf("outcome" to "succeeded", "createdVersion" to request.containsKey("graphDefinition"))
            )

            // Refresh connection managers so topic subscriptions stay in sync with graph changes
            val refreshMqtt = mqttConnectionManager
            val refreshWebSocket = webSocketConnectionManager
            afterCommit.run {
                refreshMqtt.refreshAll()
                refreshWebSocket.refreshAll()
            }

            Response.ok(pipelineToMap(pipeline)).build()
        } else {
            Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        }
    }
    
    /**
     * Rebuild the connector_pipeline_map for a single pipeline after its graph is saved.
     * Deletes all existing mappings for this pipeline, then re-inserts one row per
     * (connectorId, nodeId, nodeType) tuple found in the graph.
     */
    private fun syncConnectorPipelineMap(pipelineId: UUID, graphDefinition: Any?) {
        if (graphDefinition !is Map<*, *>) return

        em.createNativeQuery("DELETE FROM connector_pipeline_map WHERE pipeline_id = :pid")
            .setParameter("pid", pipelineId)
            .executeUpdate()

        val nodes = graphDefinition["nodes"] as? List<*> ?: return
        for (node in nodes) {
            if (node !is Map<*, *>) continue
            val connectorId = node["connectorId"]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val nodeId   = node["id"]?.toString() ?: continue
            val nodeType = node["type"]?.toString() ?: continue
            val connectorUuid = try { UUID.fromString(connectorId) } catch (_: Exception) { continue }
            if (dbKind == "h2") {
                // H2 test schema lacks PostgreSQL's gen_random_uuid()/ON CONFLICT; production
                // always uses the atomic path below. The map was just cleared for this pipeline,
                // so a plain insert is equivalent.
                em.createNativeQuery(
                    "INSERT INTO connector_pipeline_map (id, connector_id, pipeline_id, node_id, node_type, created_at) VALUES (:id, :cid, :pid, :nid, :ntype, :createdAt)"
                )
                    .setParameter("id", UUID.randomUUID())
                    .setParameter("cid", connectorUuid)
                    .setParameter("pid", pipelineId)
                    .setParameter("nid", nodeId)
                    .setParameter("ntype", nodeType)
                    .setParameter("createdAt", java.time.Instant.now())
                    .executeUpdate()
            } else {
                em.createNativeQuery(
                    """INSERT INTO connector_pipeline_map (id, connector_id, pipeline_id, node_id, node_type)
                       VALUES (gen_random_uuid(), :cid, :pid, :nid, :ntype)
                       ON CONFLICT (connector_id, pipeline_id, node_id) DO NOTHING"""
                )
                    .setParameter("cid", connectorUuid)
                    .setParameter("pid", pipelineId)
                    .setParameter("nid", nodeId)
                    .setParameter("ntype", nodeType)
                    .executeUpdate()
            }
        }
    }

    /**
     * Implements `enqueuePipelineRun` for this source unit.
     */
    private fun enqueuePipelineRun(
        pipeline: Pipeline,
        triggerType: TriggerType,
        data: Map<String, Any?> = emptyMap(),
        retryOfRunId: UUID? = null
    ): PipelineRun {
        val runId = try {
            runQueue.enqueue(pipeline.id!!, triggerType, mapOf("_triggerType" to triggerType.name) + data, retryOfRunId, persistRun = true)
        } catch (e: PipelineQueueUnavailableException) {
            throw WebApplicationException(
                Response.status(503).header("Retry-After", 5).entity(mapOf("error" to e.message)).build()
            )
        }
        return em.find(PipelineRun::class.java, runId)
    }

    /** Input of the run being retried: the stored trigger data of a failed run, if any. */
    private fun retryInput(sourceRun: PipelineRun): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val stored = sourceRun.inputPayload
            ?.let { runCatching { objectMapper.readValue(it, Map::class.java) as Map<String, Any?> }.getOrNull() }
            .orEmpty()
        return stored.filterKeys { it != "_runId" && it != "_pipelineId" } + ("_retryOfRunId" to sourceRun.id.toString())
    }

    @POST
    @Path("/{id}/run")
    @Transactional
    /**
     * Implements `trigger` for this source unit.
     */
    fun trigger(@PathParam("id") id: String, @QueryParam("triggerType") triggerType: String?): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            parseUuid(id, "pipeline id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val pipeline = em.find(Pipeline::class.java, pipelineId)
        return if (pipeline != null) {
            val tenantId = pipeline.tenant?.id?.toString()
                ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
            requireTenantAccess(currentUser, tenantId, "pipeline:execute")?.let { return it }
            val parsedTriggerType = try {
                triggerType?.let { TriggerType.valueOf(it.uppercase()) } ?: TriggerType.MANUAL
            } catch (_: IllegalArgumentException) {
                return Response.status(400).entity(mapOf("error" to "Invalid triggerType")).build()
            }
            val run = enqueuePipelineRun(pipeline, parsedTriggerType)
            audit.record(
                currentUser.id,
                pipeline.tenant?.id,
                "pipeline.run.triggered",
                "pipeline_run",
                run.id.toString(),
                mapOf("outcome" to "accepted", "pipelineId" to pipeline.id.toString(), "triggerType" to parsedTriggerType.name)
            )

            Response.status(201).entity(
                mapOf(
                    "id" to run.id,
                    "status" to run.status.name,
                    "triggerType" to run.triggerType.name,
                    "startedAt" to run.startedAt,
                    "retryOfRunId" to run.retryOfRunId
                )
            ).build()
        } else {
            Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        }
    }

    @POST
    @Path("/{id}/runs/{runId}/retry")
    @Transactional
    /**
     * Implements `retryRun` for this source unit.
     */
    fun retryRun(@PathParam("id") id: String, @PathParam("runId") runId: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            parseUuid(id, "pipeline id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val runUuid = try {
            parseUuid(runId, "run id")
        } catch (e: WebApplicationException) {
            return e.response
        }

        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:execute")?.let { return it }

        val sourceRun = em.find(PipelineRun::class.java, runUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Run not found")).build()
        if (sourceRun.pipeline?.id != pipeline.id) {
            return Response.status(404).entity(mapOf("error" to "Run not found for this pipeline")).build()
        }
        if (sourceRun.status == PipelineRunStatus.PENDING || sourceRun.status == PipelineRunStatus.RUNNING) {
            return Response.status(409).entity(mapOf("error" to "Run is still in progress and cannot be retried yet")).build()
        }

        val retriedRun = enqueuePipelineRun(
            pipeline,
            sourceRun.triggerType,
            retryInput(sourceRun),
            sourceRun.id
        )
        audit.record(
            currentUser.id,
            pipeline.tenant?.id,
            "pipeline.run.retried",
            "pipeline_run",
            retriedRun.id.toString(),
            mapOf("outcome" to "accepted", "pipelineId" to pipeline.id.toString(), "retryOfRunId" to sourceRun.id.toString())
        )

        return Response.status(201).entity(
            mapOf(
                "id" to retriedRun.id,
                "status" to retriedRun.status.name,
                "triggerType" to retriedRun.triggerType.name,
                "startedAt" to retriedRun.startedAt,
                "retryOfRunId" to sourceRun.id
            )
        ).build()
    }

    @POST
    @Path("/{id}/runs/{runId}/cancel")
    @Transactional
    /**
     * Evaluates the named capability or state predicate.
     */
    fun cancelRun(@PathParam("id") id: String, @PathParam("runId") runId: String): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            parseUuid(id, "pipeline id")
        } catch (e: WebApplicationException) {
            return e.response
        }
        val runUuid = try {
            parseUuid(runId, "run id")
        } catch (e: WebApplicationException) {
            return e.response
        }

        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:execute")?.let { return it }

        val run = em.find(PipelineRun::class.java, runUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Run not found")).build()
        if (run.pipeline?.id != pipeline.id) {
            return Response.status(404).entity(mapOf("error" to "Run not found for this pipeline")).build()
        }

        if (com.dataturntable.pipeline.PipelineRunStateMachine.terminal(run.status)) {
            return Response.status(409).entity(mapOf("error" to "Run is already completed")).build()
        }

        val previousStatus = run.status
        run.markCancelled()
        run.errorMessage = "Cancelled by user"
        run.persist()
        audit.record(
            currentUser.id,
            pipeline.tenant?.id,
            "pipeline.run.cancelled",
            "pipeline_run",
            run.id.toString(),
            mapOf("pipelineId" to pipeline.id, "previousStatus" to previousStatus.name)
        )

        return Response.ok(
            mapOf(
                "id" to run.id,
                "status" to run.status.name,
                "completedAt" to run.completedAt,
                "errorMessage" to run.errorMessage,
                "retryOfRunId" to run.retryOfRunId
            )
        ).build()
    }
    
    @GET
    @Path("/{id}/runs")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getRuns(
        @PathParam("id") id: String,
        @QueryParam("limit") limit: Int?,
        @QueryParam("includeDetails") includeDetails: Boolean?,
        @QueryParam("startedFrom") startedFrom: String?,
        @QueryParam("startedTo") startedTo: String?,
        @QueryParam("runStatus") runStatus: String?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid pipeline id")).build()
        }

        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }
        val maxRows = (limit ?: 20).coerceIn(1, 200)
        val withDetails = includeDetails != false
        val fromInstant = if (startedFrom.isNullOrBlank()) {
            null
        } else {
            try {
                java.time.Instant.parse(startedFrom)
            } catch (_: Exception) {
                return Response.status(400).entity(mapOf("error" to "Invalid startedFrom; expected ISO-8601 timestamp")).build()
            }
        }
        val toInstant = if (startedTo.isNullOrBlank()) {
            null
        } else {
            try {
                java.time.Instant.parse(startedTo)
            } catch (_: Exception) {
                return Response.status(400).entity(mapOf("error" to "Invalid startedTo; expected ISO-8601 timestamp")).build()
            }
        }
        if (fromInstant != null && toInstant != null && fromInstant.isAfter(toInstant)) {
            return Response.status(400).entity(mapOf("error" to "startedFrom must be before startedTo")).build()
        }
        val runStatusEnum = if (runStatus.isNullOrBlank()) {
            null
        } else {
            try {
                PipelineRunStatus.valueOf(runStatus.uppercase())
            } catch (_: Exception) {
                return Response.status(400).entity(mapOf("error" to "Invalid runStatus")).build()
            }
        }

        val jpql = StringBuilder("SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId")
        if (fromInstant != null) jpql.append(" AND r.startedAt >= :from")
        if (toInstant != null) jpql.append(" AND r.startedAt <= :to")
        if (runStatusEnum != null) jpql.append(" AND r.status = :runStatus")
        jpql.append(" ORDER BY r.startedAt DESC")

        val query = em.createQuery(jpql.toString(), PipelineRun::class.java)
            .setParameter("pipelineId", pipelineId)
            .setMaxResults(maxRows)
        if (fromInstant != null) query.setParameter("from", fromInstant)
        if (toInstant != null) query.setParameter("to", toInstant)
        if (runStatusEnum != null) query.setParameter("runStatus", runStatusEnum)

        val runs = query.resultList
        return Response.ok(
            runs.map {
                val metrics = if (withDetails) {
                    try {
                        if (it.metrics.isNullOrBlank()) emptyMap<String, Any>()
                        else objectMapper.readValue(it.metrics, Map::class.java)
                    } catch (_: Exception) {
                        mapOf("raw" to it.metrics)
                    }
                } else {
                    emptyMap<String, Any>()
                }
                val durationMs = if (it.completedAt != null) {
                    java.time.Duration.between(it.startedAt, it.completedAt).toMillis()
                } else {
                    null
                }

                val result = if (withDetails) metrics["result"] as? Map<*, *> else null
                val alertEvaluation = if (withDetails) result?.get("alertEvaluation") else null
                val alertsFired = if (withDetails) {
                    when (val value = result?.get("alertsFired")) {
                        is Number -> value.toInt()
                        else -> null
                    }
                } else {
                    null
                }
                @Suppress("UNCHECKED_CAST")
                val metricsModuleLogs = if (withDetails) metrics["moduleLogs"] as? List<*> else null
                val executionLog = if (withDetails) metrics["executionLog"] else null

                // Fall back to DB node logs when metrics don't contain moduleLogs
                // (e.g. failed runs, or RUNNING runs where node logs are committed progressively)
                val moduleLogs: Any? = if (withDetails) {
                    if (metricsModuleLogs != null && metricsModuleLogs.isNotEmpty()) {
                        metricsModuleLogs
                    } else {
                        val runId = it.id
                        if (runId != null) {
                            val dbLogs = PipelineRunNodeLog.findByRunId(runId)
                            val metricsLogsByNodeId = (metricsModuleLogs ?: emptyList<Any>())
                                .filterIsInstance<Map<*, *>>()
                                .associateBy { m -> m["nodeId"]?.toString() ?: "" }
                            if (dbLogs.isNotEmpty()) {
                                dbLogs.map { log ->
                                    val metricsEntry = metricsLogsByNodeId[log.nodeId]
                                    mapOf(
                                        "nodeId" to log.nodeId,
                                        "stage" to log.nodeType,
                                        "moduleName" to log.moduleName,
                                        "success" to log.success,
                                        "stdout" to log.stdout,
                                        "stderr" to log.stderr,
                                        "error" to log.errorMessage,
                                        "durationMs" to log.durationMs,
                                        "executedAt" to log.executedAt,
                                        "result" to metricsEntry?.get("result"),
                                        "order" to metricsEntry?.get("order"),
                                        "connector" to metricsEntry?.get("connector")
                                    )
                                }
                            } else null
                        } else null
                    }
                } else null

                mapOf(
                    "id" to it.id,
                    "status" to it.status.name,
                    "triggerType" to it.triggerType.name,
                    "retryOfRunId" to it.retryOfRunId,
                    "startedAt" to it.startedAt,
                    "completedAt" to it.completedAt,
                    "durationMs" to durationMs,
                    "errorMessage" to it.errorMessage,
                    "metrics" to metrics,
                    "moduleLogs" to moduleLogs,
                    "executionLog" to executionLog,
                    "alertEvaluation" to alertEvaluation,
                    "alertsFired" to alertsFired
                )
            }
        ).build()
    }

    @GET
    @Path("/{id}/runs/{runId}")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getRun(
        @PathParam("id") id: String,
        @PathParam("runId") runId: String,
        @QueryParam("includeDetails") includeDetails: Boolean?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid pipeline id")).build()
        }
        val runUuid = try {
            UUID.fromString(runId)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid run id")).build()
        }

        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }

        val run = em.find(PipelineRun::class.java, runUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Run not found")).build()
        if (run.pipeline?.id != pipeline.id) {
            return Response.status(404).entity(mapOf("error" to "Run not found for this pipeline")).build()
        }

        val withDetails = includeDetails != false
        val metrics = if (withDetails) {
            try {
                if (run.metrics.isNullOrBlank()) emptyMap<String, Any>()
                else objectMapper.readValue(run.metrics, Map::class.java)
            } catch (_: Exception) {
                mapOf("raw" to run.metrics)
            }
        } else {
            emptyMap<String, Any>()
        }
        val durationMs = if (run.completedAt != null) {
            java.time.Duration.between(run.startedAt, run.completedAt).toMillis()
        } else {
            null
        }
        val result = if (withDetails) metrics["result"] as? Map<*, *> else null
        val alertEvaluation = if (withDetails) result?.get("alertEvaluation") else null
        val alertsFired = if (withDetails) {
            when (val value = result?.get("alertsFired")) {
                is Number -> value.toInt()
                else -> null
            }
        } else {
            null
        }
        val executionLog = if (withDetails) metrics["executionLog"] else null

        // Load persisted node logs from DB, enriched with result from metrics (result not stored in DB)
        @Suppress("UNCHECKED_CAST")
        val metricsModuleLogs = metrics["moduleLogs"] as? List<*> ?: emptyList<Any>()
        val metricsLogsByNodeId: Map<String, Map<*, *>> = metricsModuleLogs
            .filterIsInstance<Map<*, *>>()
            .associateBy { it["nodeId"]?.toString() ?: "" }

        val dbNodeLogs = if (withDetails) {
            PipelineRunNodeLog.findByRunId(runUuid).map { log ->
                val metricsEntry = metricsLogsByNodeId[log.nodeId]
                mapOf(
                    "nodeId" to log.nodeId,
                    "stage" to log.nodeType,
                    "moduleName" to log.moduleName,
                    "success" to log.success,
                    "stdout" to log.stdout,
                    "stderr" to log.stderr,
                    "error" to log.errorMessage,
                    "durationMs" to log.durationMs,
                    "executedAt" to log.executedAt,
                    "result" to metricsEntry?.get("result"),
                    "order" to metricsEntry?.get("order"),
                    "connector" to metricsEntry?.get("connector")
                )
            }
        } else null
        val moduleLogs = if (withDetails) (dbNodeLogs?.takeIf { it.isNotEmpty() } ?: metricsModuleLogs.ifEmpty { null }) else null

        return Response.ok(
            mapOf(
                "id" to run.id,
                "status" to run.status.name,
                "triggerType" to run.triggerType.name,
                "retryOfRunId" to run.retryOfRunId,
                "startedAt" to run.startedAt,
                "completedAt" to run.completedAt,
                "durationMs" to durationMs,
                "errorMessage" to run.errorMessage,
                "metrics" to metrics,
                "moduleLogs" to moduleLogs,
                "executionLog" to executionLog,
                "alertEvaluation" to alertEvaluation,
                "alertsFired" to alertsFired
            )
        ).build()
    }

    @GET
    @Path("/{id}/runs/{runId}/logs")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getRunLogs(
        @PathParam("id") id: String,
        @PathParam("runId") runId: String
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try { UUID.fromString(id) } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid pipeline id")).build()
        }
        val runUuid = try { UUID.fromString(runId) } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid run id")).build()
        }
        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }
        val run = em.find(PipelineRun::class.java, runUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Run not found")).build()
        if (run.pipeline?.id != pipeline.id)
            return Response.status(404).entity(mapOf("error" to "Run not found for this pipeline")).build()

        val logs = PipelineRunNodeLog.findByRunId(runUuid).map { log ->
            mapOf(
                "id" to log.id,
                "nodeId" to log.nodeId,
                "stage" to log.nodeType,
                "moduleName" to log.moduleName,
                "success" to log.success,
                "stdout" to log.stdout,
                "stderr" to log.stderr,
                "error" to log.errorMessage,
                "durationMs" to log.durationMs,
                "executedAt" to log.executedAt
            )
        }
        return Response.ok(mapOf("runId" to run.id, "logs" to logs)).build()
    }

    @GET
    @Path("/{id}/runs/{runId}/lineage")
    /**
     * Retrieves or enumerates the requested state.
     */
    fun getRunLineage(
        @PathParam("id") id: String,
        @PathParam("runId") runId: String,
        @QueryParam("maxDepth") maxDepth: Int?,
        @QueryParam("direction") direction: String?,
        @QueryParam("statuses") statuses: String?,
        @QueryParam("statusPreset") statusPreset: String?,
        @QueryParam("includeDetails") includeDetails: Boolean?,
        @QueryParam("safeScopePolicy") safeScopePolicy: String?
    ): Response {
        val currentUser = currentUser() ?: return Response.status(401).entity(mapOf("error" to "Unauthorized")).build()
        val pipelineId = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid pipeline id")).build()
        }
        val runUuid = try {
            UUID.fromString(runId)
        } catch (_: Exception) {
            return Response.status(400).entity(mapOf("error" to "Invalid run id")).build()
        }

        val pipeline = em.find(Pipeline::class.java, pipelineId)
            ?: return Response.status(404).entity(mapOf("error" to "Pipeline not found")).build()
        val tenantId = pipeline.tenant?.id?.toString()
            ?: return Response.status(400).entity(mapOf("error" to "Pipeline tenant not found")).build()
        requireTenantAccess(currentUser, tenantId, "pipeline:read")?.let { return it }

        val run = em.find(PipelineRun::class.java, runUuid)
            ?: return Response.status(404).entity(mapOf("error" to "Run not found")).build()
        if (run.pipeline?.id != pipeline.id) {
            return Response.status(404).entity(mapOf("error" to "Run not found for this pipeline")).build()
        }
        val depthLimit = (maxDepth ?: 20).coerceIn(1, 200)
        val normalizedDirection = when (direction?.trim()?.lowercase()) {
            null, "", "both" -> "both"
            "ancestors" -> "ancestors"
            "descendants" -> "descendants"
            else -> return Response.status(400)
                .entity(mapOf("error" to "Invalid direction. Allowed values: both, ancestors, descendants"))
                .build()
        }
        val includeAncestors = normalizedDirection != "descendants"
        val includeDescendants = normalizedDirection != "ancestors"
        val normalizedStatusPreset = when (statusPreset?.trim()?.lowercase()) {
            null, "", "all" -> "all"
            "failures" -> "failures"
            "inflight" -> "inflight"
            "terminal" -> "terminal"
            else -> return Response.status(400)
                .entity(mapOf("error" to "Invalid statusPreset. Allowed values: all, failures, inflight, terminal"))
                .build()
        }
        val statusFilter: Set<PipelineRunStatus>? = if (!statuses.isNullOrBlank()) {
            val parsed = statuses
                .split(',')
                .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                .map {
                    try {
                        PipelineRunStatus.valueOf(it.uppercase())
                    } catch (_: IllegalArgumentException) {
                        return Response.status(400)
                            .entity(mapOf("error" to "Invalid statuses filter. Allowed values: PENDING, RUNNING, SUCCESS, FAILED, CANCELLED"))
                            .build()
                    }
                }
                .toSet()
            if (parsed.isEmpty()) {
                return Response.status(400)
                    .entity(mapOf("error" to "Invalid statuses filter. Provide at least one status value"))
                    .build()
            }
            parsed
        } else {
            when (normalizedStatusPreset) {
                "failures" -> setOf(PipelineRunStatus.FAILED)
                "inflight" -> setOf(PipelineRunStatus.RUNNING, PipelineRunStatus.PENDING)
                "terminal" -> setOf(PipelineRunStatus.SUCCESS, PipelineRunStatus.FAILED, PipelineRunStatus.CANCELLED)
                else -> null
            }
        }
        val resolvedStatusPreset = if (!statuses.isNullOrBlank()) "custom" else normalizedStatusPreset
        val normalizedSafeScopePolicy = when (safeScopePolicy?.trim()?.lowercase()) {
            null, "", "auto" -> "AUTO"
            "run" -> "RUN"
            "pipeline" -> "PIPELINE"
            else -> return Response.status(400)
                .entity(mapOf("error" to "Invalid safeScopePolicy. Allowed values: auto, run, pipeline"))
                .build()
        }
        val orderedStatuses = statusFilter
            ?.let { selected -> PipelineRunStatus.entries.filter { selected.contains(it) } }
            ?.map { it.name }
        val defaultDepth = 20
        val withDetails = includeDetails == true
        val lineageStartedNs = System.nanoTime()

        /**
         * Implements `includeByStatus` for this source unit.
         */
        fun includeByStatus(status: PipelineRunStatus): Boolean = statusFilter?.contains(status) ?: true

        /**
         * Processes the named request, event, or operation.
         */
        fun runSummary(item: PipelineRun, lineageDepth: Int? = null): Map<String, Any?> {
            val metrics = if (withDetails) {
                try {
                    if (item.metrics.isNullOrBlank()) emptyMap<String, Any>()
                    else objectMapper.readValue(item.metrics, Map::class.java) as Map<String, Any>
                } catch (_: Exception) {
                    mapOf("raw" to item.metrics)
                }
            } else {
                emptyMap<String, Any>()
            }
            val durationMs = if (item.completedAt != null) {
                java.time.Duration.between(item.startedAt, item.completedAt).toMillis()
            } else {
                null
            }
            val result = if (withDetails) metrics["result"] as? Map<*, *> else null
            val alertEvaluation = if (withDetails) result?.get("alertEvaluation") else null
            val alertsFired = if (withDetails) {
                when (val value = result?.get("alertsFired")) {
                    is Number -> value.toInt()
                    else -> null
                }
            } else {
                null
            }
            val moduleLogs = if (withDetails) metrics["moduleLogs"] else null
            val executionLog = if (withDetails) metrics["executionLog"] else null
            val summary = mapOf(
                "id" to item.id,
                "status" to item.status.name,
                "triggerType" to item.triggerType.name,
                "retryOfRunId" to item.retryOfRunId,
                "startedAt" to item.startedAt,
                "completedAt" to item.completedAt,
                "durationMs" to durationMs,
                "errorMessage" to item.errorMessage,
                "metrics" to metrics,
                "moduleLogs" to moduleLogs,
                "executionLog" to executionLog,
                "alertEvaluation" to alertEvaluation,
                "alertsFired" to alertsFired
            )
            return if (lineageDepth == null) summary else summary + mapOf("lineageDepth" to lineageDepth)
        }

        val ancestors = mutableListOf<Map<String, Any?>>()
        var ancestorsTotal = 0
        val ancestorsStatusCounts = mutableMapOf<String, Int>()
        var currentRetryId = run.retryOfRunId
        var ancestorDepth = -1
        var guard = 0
        var ancestorsTruncated = false
        if (includeAncestors) {
            while (currentRetryId != null && guard < depthLimit) {
                val ancestor = em.find(PipelineRun::class.java, currentRetryId) ?: break
                if (ancestor.pipeline?.id != pipeline.id) break
                ancestorsTotal += 1
                ancestorsStatusCounts[ancestor.status.name] = (ancestorsStatusCounts[ancestor.status.name] ?: 0) + 1
                if (includeByStatus(ancestor.status)) {
                    ancestors.add(runSummary(ancestor, ancestorDepth))
                }
                currentRetryId = ancestor.retryOfRunId
                ancestorDepth -= 1
                guard += 1
            }
            if (currentRetryId != null && guard >= depthLimit) {
                ancestorsTruncated = true
            }
        }

        val descendants = mutableListOf<Map<String, Any?>>()
        var descendantsTotal = 0
        val descendantsStatusCounts = mutableMapOf<String, Int>()
        var latestDescendant: PipelineRun? = null
        val queue = ArrayDeque<Pair<UUID, Int>>()
        val frontierAtDepthLimit = mutableSetOf<UUID>()
        run.id?.let { queue.add(it to 0) }
        var visited = 0
        var descendantsTruncated = false
        if (includeDescendants) {
            while (queue.isNotEmpty() && visited < (depthLimit * 10)) {
                val (parentId, parentDepth) = queue.removeFirst()
                if (parentDepth >= depthLimit) {
                    frontierAtDepthLimit.add(parentId)
                    continue
                }
                val children = em.createQuery(
                    "SELECT r FROM PipelineRun r WHERE r.pipeline.id = :pipelineId AND r.retryOfRunId = :retryOf ORDER BY r.startedAt ASC",
                    PipelineRun::class.java
                )
                    .setParameter("pipelineId", pipeline.id)
                    .setParameter("retryOf", parentId)
                    .resultList
                children.forEach { child ->
                    descendantsTotal += 1
                    descendantsStatusCounts[child.status.name] = (descendantsStatusCounts[child.status.name] ?: 0) + 1
                    if (includeByStatus(child.status)) {
                        descendants.add(runSummary(child, parentDepth + 1))
                    }
                    if (latestDescendant == null || child.startedAt.isAfter(latestDescendant?.startedAt)) {
                        latestDescendant = child
                    }
                    child.id?.let { queue.add(it to (parentDepth + 1)) }
                }
                visited += 1
            }
            if (queue.isNotEmpty()) {
                descendantsTruncated = true
            } else if (frontierAtDepthLimit.isNotEmpty()) {
                val descendantsBeyondDepth = em.createQuery(
                    "SELECT COUNT(r) FROM PipelineRun r WHERE r.pipeline.id = :pipelineId AND r.retryOfRunId IN :frontier",
                    java.lang.Long::class.java
                )
                    .setParameter("pipelineId", pipeline.id)
                    .setParameter("frontier", frontierAtDepthLimit)
                    .singleResult > 0
                descendantsTruncated = descendantsTruncated || descendantsBeyondDepth
            }
        }

        val rootRunId = ancestors.lastOrNull()?.get("id") ?: run.id
        val latestDescendantRunId = if (includeDescendants) latestDescendant?.id else null
        val rootRunInView = rootRunId == run.id || ancestors.any { it["id"] == rootRunId }
        val latestDescendantRunInView = latestDescendantRunId != null && descendants.any { it["id"] == latestDescendantRunId }
        val lineageQueryMs = (System.nanoTime() - lineageStartedNs) / 1_000_000
        val buildStartedNs = System.nanoTime()
        val isLineageTruncated = ancestorsTruncated || descendantsTruncated
        val estimatedNodesInResponse = 1 + ancestors.size + descendants.size
        val estimatedPayloadBytes = estimatedNodesInResponse * if (withDetails) 2200 else 260
        val estimatedPayloadClass = when {
            estimatedPayloadBytes < 50_000 -> "SMALL"
            estimatedPayloadBytes < 200_000 -> "MEDIUM"
            else -> "LARGE"
        }
        val nextRecommendedDepth = if (isLineageTruncated && depthLimit < 200) {
            minOf(200, if (depthLimit < 20) 20 else depthLimit + 20)
        } else {
            null
        }
        val lineageBuildMs = (System.nanoTime() - buildStartedNs) / 1_000_000
        val lineageTotalMs = (System.nanoTime() - lineageStartedNs) / 1_000_000
        val lineageMeasuredAt = java.time.Instant.now()
        val heavyQuery = lineageTotalMs >= 250
        val heavyPayload = estimatedPayloadClass == "LARGE"
        val lineagePerformanceHint = when {
            heavyQuery && heavyPayload -> "HEAVY_BOTH"
            heavyQuery -> "HEAVY_QUERY"
            heavyPayload -> "HEAVY_PAYLOAD"
            else -> "NORMAL"
        }
        val recommendedAction = when {
            withDetails && heavyPayload -> "SWITCH_TO_SUMMARY"
            heavyQuery && depthLimit > defaultDepth -> "REDUCE_DEPTH"
            else -> "NONE"
        }
        val recommendedSafeFetchMode = if (recommendedAction == "SWITCH_TO_SUMMARY") "SUMMARY" else if (withDetails) "DETAILS" else "SUMMARY"
        val recommendedSafeDepth = if (recommendedAction == "REDUCE_DEPTH") {
            maxOf(defaultDepth, depthLimit - 20)
        } else {
            depthLimit
        }
        val recommendedSafeReason = if (recommendedAction == "NONE") null else recommendedAction
        val recommendedSafeTtlHours = 168
        val recommendedSafeScope = when {
            recommendedAction == "NONE" -> "RUN"
            heavyQuery || heavyPayload -> "PIPELINE"
            else -> "RUN"
        }
        val appliedSafeScope = if (normalizedSafeScopePolicy == "AUTO") recommendedSafeScope else normalizedSafeScopePolicy

        return Response.ok(
            mapOf(
                "run" to runSummary(run),
                "ancestors" to ancestors,
                "descendants" to descendants,
                "rootRunId" to rootRunId,
                "latestDescendantRunId" to latestDescendantRunId,
                "maxDepth" to depthLimit,
                "defaultDepth" to defaultDepth,
                "includeDetails" to withDetails,
                "direction" to normalizedDirection,
                "statuses" to orderedStatuses,
                "statusPreset" to resolvedStatusPreset,
                "statusFiltered" to (statusFilter != null),
                "rootRunInView" to rootRunInView,
                "latestDescendantRunInView" to latestDescendantRunInView,
                "estimatedNodesInResponse" to estimatedNodesInResponse,
                "estimatedPayloadBytes" to estimatedPayloadBytes,
                "estimatedPayloadClass" to estimatedPayloadClass,
                "lineageQueryMs" to lineageQueryMs,
                "lineageBuildMs" to lineageBuildMs,
                "lineageTotalMs" to lineageTotalMs,
                "lineageMeasuredAt" to lineageMeasuredAt,
                "lineagePerformanceHint" to lineagePerformanceHint,
                "recommendedAction" to recommendedAction,
                "recommendedSafeFetchMode" to recommendedSafeFetchMode,
                "recommendedSafeDepth" to recommendedSafeDepth,
                "recommendedSafeReason" to recommendedSafeReason,
                "recommendedSafeTtlHours" to recommendedSafeTtlHours,
                "recommendedSafeScope" to recommendedSafeScope,
                "safeScopePolicy" to normalizedSafeScopePolicy,
                "appliedSafeScope" to appliedSafeScope,
                "ancestorsTotal" to ancestorsTotal,
                "ancestorsStatusCounts" to ancestorsStatusCounts,
                "descendantsTotal" to descendantsTotal,
                "descendantsStatusCounts" to descendantsStatusCounts,
                "ancestorsTruncated" to ancestorsTruncated,
                "descendantsTruncated" to descendantsTruncated,
                "nextRecommendedDepth" to nextRecommendedDepth
            )
        ).build()
    }
}
