package com.dataturntable.engine

import com.dataturntable.module.ModuleType
import com.dataturntable.module.ModuleVersion
import com.dataturntable.module.ModelArtifactService
import com.dataturntable.execution.ExecutionLimits
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private val isWindows = System.getProperty("os.name")?.startsWith("Windows", ignoreCase = true) == true

/**
 * Builds a `KEY=value` argument for `docker run -e`. On Windows, `java.lang.ProcessBuilder`
 * launches the child process via `CreateProcess`, whose argument re-quoting silently drops
 * embedded double quotes that aren't escaped first (verified: an unescaped `-e
 * INPUT_DATA={"value":1}` arrives at the container as `{value:1}`, invalid JSON, so a module's
 * `json.loads()` silently fails and it sees an empty payload instead of failing loudly). This
 * affects every `-e` value that can contain a `"` — JSON payloads and, worse, arbitrary user
 * module source code. POSIX `exec` (Linux prod/CI) passes argv literally and needs no escaping.
 * Shared by DockerService and WarmContainerPool, the two places that shell out to `docker run`.
 */
internal fun envArg(key: String, value: String): String {
    val safeValue = if (isWindows) value.replace("\"", "\\\"") else value
    return "$key=$safeValue"
}

/** A memory limit in Docker's notation (`512m`, `2g`, bytes without a unit) in MiB. */
internal fun memoryMiB(limit: String): Int {
    val text = limit.trim().lowercase().removeSuffix("b")
    val number = text.trimEnd('k', 'm', 'g').toLongOrNull()
    val mebibytes = when (text.lastOrNull()) { 'k' -> number?.div(1024); 'm' -> number; 'g' -> number?.times(1024); else -> number?.div(1024 * 1024) }
    return requireNotNull(mebibytes?.toInt()) { "dataturntable.docker.resources.memory-limit is not a memory size: $limit" }
}

/** 137 (or -9 for a child process) is a kill, which the platform itself reports as a timeout. */
internal fun exitMessage(exitCode: Int): String =
    if (exitCode == 137 || exitCode == -9) "The module was stopped, most likely because it needed more memory than its limit allows"
    else "Container exited with code $exitCode"

/**
 * Defines the class `ModuleExecutionOutput`, the contract implemented by this source unit.
 */
data class ModuleExecutionOutput(
    val result: Any?,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val durationMs: Long
)

/**
 * Defines the class `ModuleExecutionException`, the contract implemented by this source unit.
 */
class ModuleExecutionException(
    message: String,
    val stdout: String = "",
    val stderr: String = "",
    val exitCode: Int? = null,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Defines the class `RawContainerResult`, the contract implemented by this source unit.
 */
private data class RawContainerResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val durationMs: Long
)

@ApplicationScoped
/**
 * Defines the class `DockerService`, the contract implemented by this source unit.
 */
class DockerService {

    private companion object {
        const val MODELS_READ_PREFIX = "__MODELS_READ__:"
        const val QUERY_PREFIX = "__QUERY__:"
        const val MAX_QUERIES_PER_EXECUTION = 100
    }

    /**
     * Answers `query_fn` calls of one execution. The module has neither network nor credentials:
     * it writes the query to stdout and reads one answer line from stdin.
     */
    private inner class ModuleQueries(private val tenantId: UUID?) {
        private var asked = 0

        fun answer(request: String): String = objectMapper.writeValueAsString(try {
            require(tenantId != null) { "query_fn is not available in this execution" }
            require(++asked <= MAX_QUERIES_PER_EXECUTION) { "More than $MAX_QUERIES_PER_EXECUTION queries in one execution" }
            @Suppress("UNCHECKED_CAST")
            mapOf("rows" to pipelineData.query(tenantId, objectMapper.readValue(request, Map::class.java) as Map<String, Any?>))
        } catch (e: Exception) {
            mapOf("error" to (e.message ?: e.javaClass.simpleName))
        })
    }

    private val LOG = Logger.getLogger(DockerService::class.java)
    private val objectMapper = com.dataturntable.json.JsonObjectMappers.create()

    // Thread pool for blocking I/O reads from warm containers
    private val io = Executors.newCachedThreadPool { r ->
        Thread(r, "dt-docker-io").also { it.isDaemon = true }
    }

    @Inject
    lateinit var warmPool: WarmContainerPool

    @Inject
    lateinit var pipelineData: com.dataturntable.service.PipelineDataService

    @Inject
    lateinit var modelArtifactService: ModelArtifactService

    @Inject
    lateinit var dependencyCache: ModuleDependencyCache

    @Inject
    lateinit var pods: KubernetesModulePods

    @ConfigProperty(name = "dataturntable.docker.module.base-image", defaultValue = "python:3.14.7-slim-trixie")
    lateinit var baseImage: String
    
    @ConfigProperty(name = "dataturntable.docker.network", defaultValue = "dataturntable")
    lateinit var networkName: String

    @ConfigProperty(name = "dataturntable.docker.allow-network", defaultValue = "false")
    var allowNetwork: Boolean = false
    
    @ConfigProperty(name = "dataturntable.docker.resources.cpu-limit", defaultValue = "1.0")
    lateinit var cpuLimit: String
    
    @ConfigProperty(name = "dataturntable.docker.resources.memory-limit", defaultValue = "512m")
    lateinit var memoryLimit: String
    
    @ConfigProperty(name = "dataturntable.docker.timeout-seconds", defaultValue = "300")
    var timeoutSeconds: Int = 300

    @ConfigProperty(name = "dataturntable.docker.resources.pids-limit", defaultValue = "128")
    var pidsLimit: Int = 128

    @ConfigProperty(name = "dataturntable.docker.resources.max-output-bytes", defaultValue = "1048576")
    var maxOutputBytes: Int = 1_048_576
    
    /**
     * Processes the named request, event, or operation.
     */
    fun executeModule(
        moduleVersion: ModuleVersion,
        inputData: Any?,
        pipelineId: String,
        runId: String,
        moduleType: ModuleType,
        /** Non-sensitive connector metadata (name, type, topic, etc.) for informational use in module. No credentials. */
        connectorMeta: Map<String, Any?>? = null,
        /** Per-request limits bypass the reusable pool so no job inherits another job's policy. */
        limits: ExecutionLimits? = null,
        /** Tenant whose tables `query_fn` reads; null: queries are refused. */
        tenantId: UUID? = null,
    ): ModuleExecutionOutput {
        val queries = ModuleQueries(tenantId)
        val code         = moduleVersion.code ?: throw IllegalStateException("Module code is empty")
        val requirements = moduleVersion.requirements ?: ""
        val scriptB64    = buildModuleScript(code, moduleType)
        val envMap       = buildEnvMap(inputData, moduleType, connectorMeta, moduleVersion.config, moduleVersion)

        // ── Try warm pool first ────────────────────────────────────────────────
        val warm = if (limits == null) warmPool.acquire(requirements, tenantId) else null
        if (warm != null) {
            LOG.debugf("Warm container hit: %s (module: %s)", warm.name, moduleVersion.module?.name)
            return try {
                val output = runJobInWarmContainer(warm, scriptB64, envMap, queries)
                warmPool.release(warm, true)
                val parsedResult = finishResult(parseResultPayload(output.stdout), moduleType, moduleVersion, runId, output.stdout)
                ModuleExecutionOutput(parsedResult, output.stdout, output.stderr, output.exitCode, output.durationMs)
            } catch (e: ModuleExecutionException) {
                warmPool.release(warm, false)
                LOG.errorf("Warm module execution failed: %s", e.message)
                throw e
            } catch (e: Exception) {
                warmPool.release(warm, false)
                throw ModuleExecutionException("Module execution failed: ${e.message}", cause = e)
            }
        }

        // ── Fallback: ephemeral container ──────────────────────────────────────
        val containerName = "dt-${pipelineId}-${runId}-${moduleType.name.lowercase()}-${UUID.randomUUID()}"
        LOG.infof("Warm pool miss — ephemeral container: %s (module: %s)", containerName, moduleVersion.module?.name)

        return try {
            val output = runContainer(
                containerName = containerName,
                scriptB64 = scriptB64,
                requirements = requirements,
                envMap = envMap,
                limits = limits ?: configuredLimits(),
                queries = queries,
            )
            cleanupContainer(containerName)

            // Proactively spawn a warm container for future runs of this module
            if (requirements.isNotBlank()) {
                io.submit {
                    val c = warmPool.spawn(requirements)
                    if (c != null) warmPool.release(c.also { it.tenantId = tenantId }, true)
                }
            }

            val parsedResult = finishResult(parseResultPayload(output.stdout), moduleType, moduleVersion, runId, output.stdout)
            ModuleExecutionOutput(parsedResult, output.stdout, output.stderr, output.exitCode, output.durationMs)
        } catch (e: ModuleExecutionException) {
            LOG.errorf("Module execution failed: %s", e.message)
            cleanupContainer(containerName)
            throw e
        } catch (e: Exception) {
            LOG.errorf("Module execution failed: %s", e.message)
            cleanupContainer(containerName)
            throw ModuleExecutionException("Module execution failed: ${e.message}", cause = e)
        }
    }

    /**
     * Send a job to a warm container and read back the result.
     * The job carries the base64-encoded module script and env vars; the runner
     * executes it in a subprocess and returns stdout/stderr/exit_code as JSON.
     */
    private fun runJobInWarmContainer(
        container: WarmContainer,
        scriptB64: String,
        envMap: Map<String, String>,
        queries: ModuleQueries,
    ): RawContainerResult {
        val job = mapOf("code" to scriptB64, "env" to envMap, "timeout" to timeoutSeconds)
        container.writer.println(objectMapper.writeValueAsString(job))

        val startedAt = System.currentTimeMillis()

        // Before the result the runner may pass on queries of the module, each answered by one line.
        val resultLine = try {
            io.submit<String?> {
                var line = container.reader.readLine()
                while (line != null && line.startsWith(QUERY_PREFIX)) {
                    container.writer.println(queries.answer(line.removePrefix(QUERY_PREFIX)))
                    line = container.reader.readLine()
                }
                line
            }.get(timeoutSeconds.toLong() + 30, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            container.destroy()
            throw ModuleExecutionException("Module execution timed out after $timeoutSeconds seconds")
        }

        if (resultLine == null) {
            throw ModuleExecutionException("Warm container closed connection unexpectedly")
        }

        val durationMs = System.currentTimeMillis() - startedAt

        @Suppress("UNCHECKED_CAST")
        val result   = objectMapper.readValue(resultLine, Map::class.java) as Map<String, Any?>
        val exitCode = (result["exit_code"] as? Int) ?: 1
        val stdout   = (result["stdout"] as? String) ?: ""
        val stderr   = (result["stderr"] as? String) ?: ""

        if (exitCode != 0) {
            throw ModuleExecutionException(
                message  = exitMessage(exitCode),
                stdout   = stdout,
                stderr   = stderr,
                exitCode = exitCode,
            )
        }
        return RawContainerResult(stdout, stderr, exitCode, durationMs)
    }

    /** Build the env map passed to warm container jobs (no MODULE_CODE — script is in job.code). */
    /**
     * Implements `buildEnvMap` for this source unit.
     */
    private fun buildEnvMap(
        inputData: Any?,
        moduleType: ModuleType,
        connectorMeta: Map<String, Any?>?,
        moduleConfig: String?,
        moduleVersion: ModuleVersion? = null,
    ): Map<String, String> {
        val map = mutableMapOf("MODULE_TYPE" to moduleType.name)
        // For MERGE nodes, inputData is a List (serialised as a JSON array); otherwise a Map or primitive.
        inputData?.let { map["INPUT_DATA"] = objectMapper.writeValueAsString(it) }
        // Non-sensitive connector metadata only; credentials are never passed to the container.
        connectorMeta?.takeIf { it.isNotEmpty() }?.let {
            map["CONNECTOR_META"] = objectMapper.writeValueAsString(it)
        }
        // Module version config (JSON), passed to the module class constructor.
        moduleConfig?.takeIf { it.isNotBlank() }?.let { map["MODULE_CONFIG"] = it }
        // MOD-15/18: the current version of every named model this module has saved, preloaded
        // once before the container starts (only `query_fn` has a channel back to the platform).
        if (moduleType == ModuleType.PROCESSING) {
            moduleVersion?.module?.id?.let { moduleId ->
                val preloaded = modelArtifactService.preload(moduleId)
                if (preloaded.artifacts.isNotEmpty()) {
                    map["MODEL_ARTIFACTS"] = objectMapper.writeValueAsString(preloaded.artifacts)
                    // MOD-16: the version travels with the data, so what a run reports as used
                    // is exactly what it was given, whatever is saved in the meantime.
                    map["MODEL_ARTIFACT_VERSIONS"] = objectMapper.writeValueAsString(preloaded.versions)
                }
            }
        }
        return map
    }

    /**
     * MOD-15: persists any model a PROCESSING module saved this execution (returned under the
     * reserved `_savedModels` key by `save_model_fn`, mirroring how ALERT modules return
     * `_DT_ALERTS` for the platform to dispatch afterward) and strips that key so it never
     * reaches the next pipeline node as ordinary output data.
     */
    private fun finishResult(parsedResult: Any?, moduleType: ModuleType, moduleVersion: ModuleVersion, runId: String, stdout: String = ""): Any? {
        if (moduleType == ModuleType.PROCESSING) recordModelReads(stdout, moduleVersion, runId)
        if (moduleType != ModuleType.PROCESSING || parsedResult !is Map<*, *>) return parsedResult
        val saved = parsedResult["_savedModels"] as? Map<*, *>
        val moduleId = moduleVersion.module?.id
        val tenantId = moduleVersion.module?.tenant?.id
        if (!saved.isNullOrEmpty() && moduleId != null && tenantId != null) {
            saved.forEach { (name, data) ->
                val n = name?.toString() ?: return@forEach
                val b64 = data?.toString() ?: return@forEach
                try {
                    modelArtifactService.save(tenantId, moduleId, n, b64, runId)
                } catch (e: Exception) {
                    LOG.errorf("Failed to save model artifact '%s' for module %s: %s", n, moduleId, e.message)
                }
            }
        }
        return if (parsedResult.containsKey("_savedModels")) parsedResult.filterKeys { it != "_savedModels" } else parsedResult
    }

    /**
     * MOD-16: the harness reports the models `load_model_fn` actually returned as
     * `__MODELS_READ__:{"name": version}` on its own line, independent of what `process()`
     * returns. Each is recorded against the run. A failure here never fails the run.
     */
    internal fun recordModelReads(stdout: String, moduleVersion: ModuleVersion, runId: String) {
        val line = stdout.lineSequence().lastOrNull { it.startsWith(MODELS_READ_PREFIX) } ?: return
        val moduleId = moduleVersion.module?.id ?: return
        val tenantId = moduleVersion.module?.tenant?.id ?: return
        try {
            val reads = objectMapper.readValue(line.removePrefix(MODELS_READ_PREFIX).trim(), Map::class.java)
            reads.forEach { (name, version) ->
                val n = name?.toString() ?: return@forEach
                val v = (version as? Number)?.toInt() ?: return@forEach
                modelArtifactService.recordRead(tenantId, moduleId, n, v, runId)
            }
        } catch (e: Exception) {
            LOG.warnf("Could not record model artifact reads for run %s: %s", runId, e.message)
        }
    }

    /**
     * Parse the structured result from container stdout.
     * Platform scripts emit the result as `__RESULT__:<json>` on its own line.
     * Everything else in stdout is user print() output.
     */
    private fun parseResultPayload(stdout: String): Any? {
        val trimmed = stdout.trim()
        if (trimmed.isBlank()) return null

        // The platform script emits exactly one sentinel line; no sentinel means no result.
        val sentinelLine = trimmed.lines()
            .lastOrNull { it.trim().startsWith("__RESULT__:") }
            ?: return null
        val json = sentinelLine.trim().removePrefix("__RESULT__:")
        return try {
            objectMapper.readValue(json, Any::class.java)
        } catch (_: Exception) { json }
    }
    
    /**
     * Processes the named request, event, or operation.
     */
    private fun runContainer(
        containerName: String,
        scriptB64: String,
        requirements: String,
        envMap: Map<String, String>,
        limits: ExecutionLimits,
        queries: ModuleQueries,
    ): RawContainerResult {
        val dockerArgs = mutableListOf(
            "docker", "run",
            "-i", "--rm",
            "--name", containerName
        )

        // Network access is opt-in at deployment level. Requirements are not installed here: the
        // module's container has no network by default, so they come pre-installed from
        // ModuleDependencyCache's volume (MOD-05).
        dockerArgs.addAll(listOf("--network", networkMode(limits)))
        val packages = dependencyCache.ensure(requirements)
        packages?.let { dockerArgs.addAll(dependencyCache.mountArgs(it)) }

        dockerArgs.addAll(sandboxArguments(limits))

        dockerArgs.addAll(listOf(baseImage, "python3", "-c", WarmContainerPool.decodeAndRun(MODULE_BOOTSTRAP)))
        
        return try {
            val process = if (pods.enabled) pods.start(containerName, MODULE_BOOTSTRAP, limits, packages) else ProcessBuilder(dockerArgs).start()
            val stdin = process.outputStream.bufferedWriter()

            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            /**
             * Initializes, connects, or acquires the named runtime resource.
             */
            fun startCollector(reader: BufferedReader, sink: StringBuilder): Thread {
                val thread = Thread {
                    var line: String? = reader.readLine()
                    while (line != null) {
                        if (sink === stdoutBuilder && line.startsWith(QUERY_PREFIX)) {
                            val answer = queries.answer(line.removePrefix(QUERY_PREFIX))
                            runCatching { stdin.write(answer); stdin.newLine(); stdin.flush() }
                        } else appendBoundedOutput(sink, line, limits.maxOutputBytes)
                        line = reader.readLine()
                    }
                }
                thread.start()
                return thread
            }

            val stdoutReader = BufferedReader(InputStreamReader(process.inputStream))
            val stderrReader = BufferedReader(InputStreamReader(process.errorStream))
            val stdoutThread = startCollector(stdoutReader, stdoutBuilder)
            val stderrThread = startCollector(stderrReader, stderrBuilder)

            val startedAt = System.currentTimeMillis()
            // The job travels over stdin: an argument or environment entry may not exceed 128 KB on Linux.
            // From its own thread, because a module that never reads must still run into the timeout.
            io.submit {
                runCatching {
                    stdin.write(objectMapper.writeValueAsString(mapOf("code" to scriptB64, "env" to envMap)))
                    stdin.newLine(); stdin.flush()
                }
            }
            val finished = process.waitFor(limits.timeoutSeconds.toLong(), TimeUnit.SECONDS)

            if (!finished) {
                process.destroyForcibly()
                throw ModuleExecutionException("Module execution timed out after ${limits.timeoutSeconds} seconds")
            }

            stdoutThread.join(1000)
            stderrThread.join(1000)

            val durationMs = System.currentTimeMillis() - startedAt

            val exitCode = process.exitValue()
            val stdout = stdoutBuilder.toString().trim()
            val stderr = stderrBuilder.toString().trim()

            if (exitCode != 0) {
                throw ModuleExecutionException(
                    message = exitMessage(exitCode),
                    stdout = stdout,
                    stderr = stderr,
                    exitCode = exitCode
                )
            }

            RawContainerResult(
                stdout = stdout,
                stderr = stderr,
                exitCode = exitCode,
                durationMs = durationMs
            )
        } catch (e: Exception) {
            if (e is ModuleExecutionException) throw e
            throw ModuleExecutionException("Failed to run container: ${e.message}", cause = e)
        }
    }

    internal fun networkMode(limits: ExecutionLimits): String =
        if (allowNetwork && limits.allowNetwork) networkName else "none"

    /** Pure policy seam: assert the security-critical Docker flags without a daemon. */
    internal fun sandboxArguments(limits: ExecutionLimits): List<String> = listOf(
            "--user", "1000:1000",
            "--read-only",
            "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges:true",
            "--pids-limit", limits.maxPids.toString(),
            "--ulimit", "nofile=1024:1024",
            "--tmpfs", "/tmp:size=${limits.temporaryDiskMiB}m",
            "--tmpfs", "/.cache",          // pip cache dir (user 1000 can't write to / otherwise)
            "--cpus", limits.cpuCores.toString(),
            "--memory", "${limits.memoryMiB}m"
        )

    /** Keeps captured process output within the caller's hard cap, including newlines. */
    internal fun appendBoundedOutput(sink: StringBuilder, line: String, maxOutputBytes: Int) {
        val remaining = maxOutputBytes - sink.length
        if (remaining <= 0) return
        sink.append(line.take(remaining))
        if (sink.length < maxOutputBytes) sink.append('\n')
    }

    private fun configuredLimits() = ExecutionLimits(
        timeoutSeconds = timeoutSeconds,
        cpuCores = cpuLimit.toDoubleOrNull() ?: 1.0,
        memoryMiB = memoryMiB(memoryLimit),
        maxPids = pidsLimit,
        maxOutputBytes = maxOutputBytes,
        allowNetwork = allowNetwork
    )
    
    /**
     * Implements `buildModuleScript` for this source unit.
     */
    internal fun buildModuleScript(code: String, moduleType: ModuleType): String {
        // Shared runtime helpers injected into every module container.
        // KEY DESIGN PRINCIPLE:
        //   IMPORT modules receive already-fetched data (INPUT_DATA env var) from the platform.
        //   EXPORT modules return shaped data; the platform delivers it via the connector.
        //   Modules never make network calls — all I/O is the platform's responsibility.
        val helperCode = """
            |import json, os, inspect
            |import sys as _dt_sys
            |
            |# The platform's inputs. Small ones are in os.environ as well; an environment entry of
            |# more than 128 KB would keep the module from starting processes of its own.
            |_dt_env = globals().get('_DT_ENV') or os.environ
            |
            |def _dt_plain(value):
            |    # json.dumps fallback for the types modules work with (MOD-08).
            |    if hasattr(value, 'to_json') and hasattr(value, 'columns'):
            |        return json.loads(value.to_json(orient='records', date_format='iso'))
            |    if hasattr(value, 'to_json') and hasattr(value, 'index'):
            |        return json.loads(value.to_json(date_format='iso'))
            |    if hasattr(value, 'tolist'):
            |        return value.tolist()
            |    if hasattr(value, 'isoformat'):
            |        return value.isoformat()
            |    raise TypeError(f'Object of type {type(value).__name__} cannot be returned from a module')
            |
            |_DT_ALERTS = []
            |
            |def alert_fn(severity='warning', message='', payload=None, title=None, channel=None, cooldown_seconds=None):
            |    # Fire an alert. Collected alerts are returned with the ALERT node result and
            |    # dispatched by the platform. channel = alert channel id or name (default: node/tenant default).
            |    _DT_ALERTS.append({'severity': severity, 'message': message, 'payload': payload,
            |                       'title': title, 'channel': channel, 'cooldownSeconds': cooldown_seconds})
            |
            |def query_fn(query):
            |    # Rows of a table of this tenant as a list of dicts, e.g.
            |    # {'table': 'readings', 'filters': {'device': 'a', 'ts': {'gte': '2026-01-01'}}, 'orderBy': 'ts', 'limit': 100}
            |    _dt_sys.__stdout__.write('\n__QUERY__:' + json.dumps(query, default=_dt_plain) + '\n')
            |    _dt_sys.__stdout__.flush()
            |    line = _dt_sys.__stdin__.readline()
            |    if not line:
            |        raise RuntimeError('query_fn is not available in this execution')
            |    answer = json.loads(line)
            |    if 'error' in answer:
            |        raise RuntimeError('query_fn: ' + answer['error'])
            |    return answer['rows']
            |
            |import base64, pickle
            |_DT_SAVED_MODELS = {}
            |_DT_LOADED_MODELS = {}
            |
            |def _model_artifacts():
            |    try:
            |        return json.loads(_dt_env.get('MODEL_ARTIFACTS', '{}'))
            |    except Exception:
            |        return {}
            |
            |def save_model_fn(name, model):
            |    # Persists a fitted model under `name` (MOD-15). The platform stores whatever
            |    # pickle.dumps produces without inspecting or executing it, as a new version;
            |    # a later execution's load_model_fn(name) sees it (MOD-18/19). Only takes effect
            |    # if this module's process() returns a dict — see the functional spec, §5.6.
            |    _DT_SAVED_MODELS[name] = base64.b64encode(pickle.dumps(model)).decode('ascii')
            |
            |def load_model_fn(name, version=None):
            |    # Returns the model this module last saved under `name` (unpickled), or None if
            |    # none was ever saved. `version` pins a specific past version if the platform
            |    # preloaded it; pinning a version this execution did NOT start with is not
            |    # supported (no live channel back to the platform mid-execution — MOD-16).
            |    if version is not None:
            |        raise NotImplementedError(
            |            'load_model_fn(name, version=...) is not supported inside a running '
            |            'module; only the latest version is preloaded per execution (MOD-16).')
            |    encoded = _model_artifacts().get(name)
            |    if encoded is None:
            |        return None
            |    model = pickle.loads(base64.b64decode(encoded))
            |    # MOD-16: remember which version this run used; reported to the platform at the end.
            |    try:
            |        _version = json.loads(_dt_env.get('MODEL_ARTIFACT_VERSIONS', '{}')).get(name)
            |    except Exception:
            |        _version = None
            |    if _version is not None:
            |        _DT_LOADED_MODELS[name] = _version
            |    return model
            |
            |def _connector_meta():
            |    # Non-sensitive connector metadata (type, name, topic, etc.) for informational use only.
            |    try:
            |        return json.loads(_dt_env.get('CONNECTOR_META', '{}'))
            |    except Exception:
            |        return {}
            |
            |def _module_config():
            |    # Module version config (JSON object) set in the module editor.
            |    try:
            |        cfg = json.loads(_dt_env.get('MODULE_CONFIG', '{}'))
            |        return cfg if isinstance(cfg, dict) else {}
            |    except Exception:
            |        return {}
            |
            |def _load_input():
            |    try:
            |        return json.loads(_dt_env.get('INPUT_DATA', '{}'))
            |    except Exception:
            |        return {}
            |
            |def _load_inputs_list():
            |    try:
            |        raw = _dt_env.get('INPUT_DATA', '[]')
            |        parsed = json.loads(raw)
            |        return parsed if isinstance(parsed, list) else [parsed]
            |    except Exception:
            |        return []
            |
            |def _call(fn, *args):
            |    # Call fn with as many args as its signature accepts (up to len(args)).
            |    try:
            |        sig = inspect.signature(fn)
            |        params = [p for p in sig.parameters.values()
            |                  if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD)]
            |        has_var = any(p.kind == p.VAR_POSITIONAL for p in sig.parameters.values())
            |        n = len(args) if has_var else min(len(params), len(args))
            |        return fn(*args[:n])
            |    except Exception as e:
            |        raise RuntimeError(f"Module call failed: {e}") from e
            |
            |def _resolve(class_name, method_name):
            |    # Find method_name on class_name instance, or as a bare function.
            |    cls = globals().get(class_name)
            |    if inspect.isclass(cls):
            |        try:
            |            inst = cls(_module_config()) if _has_config_init(cls) else cls()
            |        except Exception as e:
            |            raise RuntimeError(f"Cannot instantiate {class_name}: {e}") from e
            |        m = getattr(inst, method_name, None)
            |        if callable(m):
            |            return m
            |    fn = globals().get(method_name)
            |    return fn if callable(fn) else None
            |
            |def _has_config_init(cls):
            |    # True only if the class defines its own __init__ accepting a config argument.
            |    if cls.__init__ is object.__init__:
            |        return False
            |    try:
            |        sig = inspect.signature(cls.__init__)
            |        params = [p for p in sig.parameters.values()
            |                  if p.name != 'self' and p.kind in
            |                  (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD, p.VAR_POSITIONAL)]
            |        return len(params) > 0
            |    except Exception:
            |        return False
        """.trimMargin()

        val script = when (moduleType) {
            ModuleType.IMPORT -> """
                |$helperCode
                |# INPUT_DATA = raw payload already fetched by the platform connector.
                |# The module's job is ONLY to parse/transform/validate it.
                |# Do NOT make network calls here — the platform handles all I/O.
                |import sys as _dt_sys
                |input_data = _load_input()
                |connector_meta = _connector_meta()
                |$code
                |fn = _resolve('ImportModule', 'parse')
                |result = _call(fn, input_data, connector_meta) if fn else input_data
                |_dt_sys.stdout.flush()
                |print('__RESULT__:' + json.dumps(result, default=_dt_plain))
            """.trimMargin()

            ModuleType.PROCESSING -> """
                |$helperCode
                |# input_data = output of the single upstream node (dict or primitive).
                |import sys as _dt_sys
                |input_data = _load_input()
                |$code
                |fn = _resolve('ProcessingModule', 'process')
                |result = _call(fn, input_data, query_fn, save_model_fn, load_model_fn) if fn else input_data
                |if _DT_SAVED_MODELS:
                |    if isinstance(result, dict):
                |        result = dict(result)
                |        result['_savedModels'] = _DT_SAVED_MODELS
                |    else:
                |        print(f"save_model_fn was called but process() returned a "
                |              f"{type(result).__name__}, not a dict — the model was NOT saved. "
                |              f"Return a dict to save a model (functional spec, §5.6).", file=_dt_sys.stderr)
                |_dt_sys.stdout.flush()
                |if _DT_LOADED_MODELS:
                |    print('__MODELS_READ__:' + json.dumps(_DT_LOADED_MODELS))
                |print('__RESULT__:' + json.dumps(result, default=_dt_plain))
            """.trimMargin()

            ModuleType.MERGE -> """
                |$helperCode
                |# inputs = list of outputs from ALL upstream nodes (always a list, ≥2 items).
                |import sys as _dt_sys
                |inputs = _load_inputs_list()
                |$code
                |fn = _resolve('MergeModule', 'merge')
                |result = _call(fn, inputs) if fn else inputs[0] if inputs else {}
                |_dt_sys.stdout.flush()
                |print('__RESULT__:' + json.dumps(result, default=_dt_plain))
            """.trimMargin()

            ModuleType.ALERT -> """
                |$helperCode
                |# input_data = upstream node output. Call alert_fn() to fire an alert.
                |# This is a TERMINAL node; alerts collected via alert_fn are returned to the platform.
                |import sys as _dt_sys
                |input_data = _load_input()
                |$code
                |fn = _resolve('AlertModule', 'evaluate')
                |result = _call(fn, input_data, alert_fn, query_fn) if fn else False
                |_dt_sys.stdout.flush()
                |print('__RESULT__:' + json.dumps({"alert_fired": bool(result) or bool(_DT_ALERTS), "alerts": _DT_ALERTS}, default=str))
            """.trimMargin()

            ModuleType.EXPORT -> """
                |$helperCode
                |# input_data = shaped payload from upstream. Return the final outbound dict.
                |# The platform delivers it to the external system — do NOT make network calls here.
                |import sys as _dt_sys
                |input_data = _load_input()
                |connector_meta = _connector_meta()
                |$code
                |fn = _resolve('ExportModule', 'shape')
                |result = _call(fn, input_data, connector_meta) if fn else input_data
                |_dt_sys.stdout.flush()
                |print('__RESULT__:' + json.dumps(result, default=_dt_plain))
            """.trimMargin()

            ModuleType.DB_LOAD -> """
                |$helperCode
                |# DB_LOAD modules are platform-managed data-source modules.
                |# metadata() may describe supported query parameters; load() returns rows.
                |import sys as _dt_sys
                |query = _load_input()
                |$code
                |meta_fn = _resolve('DbLoadModule', 'metadata')
                |load_fn = _resolve('DbLoadModule', 'load')
                |metadata = _call(meta_fn) if meta_fn else {}
                |result = _call(load_fn, query, {"metadata": metadata, "connector_meta": _connector_meta()}) if load_fn else []
                |_dt_sys.stdout.flush()
                |print('__RESULT__:' + json.dumps(result, default=_dt_plain))
            """.trimMargin()

            ModuleType.DB_SAVE -> """
                |$helperCode
                |# DB_SAVE modules are platform-managed data-sink modules.
                |# metadata() may describe write semantics; prepare() normalizes rows to persist.
                |import sys as _dt_sys
                |input_data = _load_input()
                |$code
                |meta_fn = _resolve('DbSaveModule', 'metadata')
                |prepare_fn = _resolve('DbSaveModule', 'prepare')
                |metadata = _call(meta_fn) if meta_fn else {}
                |result = _call(prepare_fn, input_data, {"metadata": metadata, "connector_meta": _connector_meta()}) if prepare_fn else input_data
                |_dt_sys.stdout.flush()
                |print('__RESULT__:' + json.dumps(result, default=_dt_plain))
            """.trimMargin()
        }

        return java.util.Base64.getEncoder().encodeToString(script.toByteArray())
    }
    
    /**
     * Implements `cleanupContainer` for this source unit.
     */
    private fun cleanupContainer(containerName: String) {
        if (pods.enabled) return // KubernetesPodProcess deletes its pod itself
        try {
            val process = ProcessBuilder("docker", "rm", "-f", containerName)
                .redirectErrorStream(true)
                .start()
            process.waitFor()
        } catch (e: Exception) {
            LOG.warnf("Failed to cleanup container %s: %s", containerName, e.message)
        }
    }
    
    /**
     * Removes, stops, or releases the requested state.
     */
    fun stopAllContainers() {
        LOG.info("Stopping all DataTurntable containers")
        
        try {
            val process = ProcessBuilder("docker", "ps", "-aq", "-f", "name=dt-")
                .redirectErrorStream(true)
                .start()
            
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val containerIds = reader.readLines()
            
            containerIds.forEach { containerId ->
                if (containerId.isNotBlank()) {
                    ProcessBuilder("docker", "rm", "-f", containerId)
                        .redirectErrorStream(true)
                        .start()
                        .waitFor()
                }
            }
        } catch (e: Exception) {
            LOG.errorf("Failed to stop containers: %s", e.message)
        }
    }
}
