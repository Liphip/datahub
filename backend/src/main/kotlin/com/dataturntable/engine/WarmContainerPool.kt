package com.dataturntable.engine

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.execution.ExecutionLimits
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.ShutdownEvent
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A long-running warm container that accepts module jobs via stdin/stdout.
 *
 * Protocol:
 *  - On startup: installs requirements (if any), then writes "__READY__\n" to stdout.
 *  - Job in:  single JSON line {"code":"<b64>","env":{...},"timeout":300}
 *  - Job out: single JSON line {"stdout":"...","stderr":"...","exit_code":0}
 *  - Termination: write "__EXIT__\n" to stdin, or destroy process.
 */
/**
 * Defines the class `WarmContainer`, the contract implemented by this source unit.
 */
data class WarmContainer(
    val name: String,
    val process: Process,
    val writer: PrintWriter,
    val reader: BufferedReader,
    /** Requirements string this container was initialised with (empty = base). */
    val requirements: String,
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** Set before the first job. A used container never runs a job of another tenant. */
    var tenantId: UUID? = null

    val alive: Boolean get() = process.isAlive

    /**
     * Removes, stops, or releases the requested state.
     */
    fun destroy() {
        runCatching { writer.println("__EXIT__"); writer.flush() }
        runCatching { process.destroyForcibly() }
    }
}

/**
 * Manages a pool of pre-warmed Docker containers to avoid cold-start latency on each run.
 *
 * Two tiers:
 *  1. Base pool – containers with no requirements installed; ready for any module that has no
 *     pip dependencies. Always kept pre-warmed to [basePoolSize].
 *  2. Used containers – kept for later runs of the same tenant with the same requirements, up to
 *     [moduleCacheMax] each and [usedMax] in total. A module could leave a process behind that reads
 *     the next job, so a container never changes the tenant.
 *
 * On acquire the caller gets an exclusive container. On release it is returned to the appropriate
 * pool (or discarded if unhealthy / pool is full). The base pool is always refilled asynchronously.
 */
@ApplicationScoped
/**
 * Defines the class `WarmContainerPool`, the contract implemented by this source unit.
 */
class WarmContainerPool {

    private val LOG = Logger.getLogger(WarmContainerPool::class.java)

    // Reuse an unbounded cached thread pool for async spawning and I/O reads.
    private val io = Executors.newCachedThreadPool { r ->
        Thread(r, "dt-warm-pool").also { it.isDaemon = true }
    }

    @Inject
    lateinit var meterRegistry: MeterRegistry

    @Inject
    lateinit var pipelineMetrics: PipelineMetrics

    @Inject
    lateinit var runtimeRoleConfig: RuntimeRoleConfig

    @Inject
    lateinit var dependencyCache: ModuleDependencyCache

    @Inject
    lateinit var pods: KubernetesModulePods

    @ConfigProperty(name = "dataturntable.docker.module.base-image", defaultValue = "python:3.14.7-slim-trixie")
    lateinit var baseImage: String

    @ConfigProperty(name = "dataturntable.docker.resources.cpu-limit", defaultValue = "1.0")
    lateinit var cpuLimit: String

    @ConfigProperty(name = "dataturntable.docker.resources.memory-limit", defaultValue = "512m")
    lateinit var memoryLimit: String

    /** Same deployment-level switch DockerService.networkMode() obeys. */
    @ConfigProperty(name = "dataturntable.docker.allow-network", defaultValue = "false")
    var allowNetwork: Boolean = false

    /** Set to false to disable the pool entirely (e.g. in dev/test). */
    @ConfigProperty(name = "dataturntable.docker.pool.enabled", defaultValue = "true")
    var poolEnabled: Boolean = true

    /** Number of base (no-requirements) containers to keep pre-warmed. */
    @ConfigProperty(name = "dataturntable.docker.pool.base-size", defaultValue = "3")
    var basePoolSize: Int = 3

    /** Maximum idle containers per tenant and requirements set. */
    @ConfigProperty(name = "dataturntable.docker.pool.module-cache-max", defaultValue = "2")
    var moduleCacheMax: Int = 2

    /** Maximum idle containers of all tenants together; the one unused the longest goes first. */
    @ConfigProperty(name = "dataturntable.docker.pool.used-max", defaultValue = "12")
    var usedMax: Int = 12

    // ── Pools ──────────────────────────────────────────────────────────────────

    private val basePool  = ConcurrentLinkedDeque<WarmContainer>()
    /** Oldest first; guarded by itself. */
    private val used = ArrayDeque<WarmContainer>()

    /** Tracks how many base containers are currently being spawned to prevent over-spawning. */
    private val spawningCount = AtomicInteger(0)

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    fun onStart(@Observes ev: StartupEvent) {
        // Register Prometheus gauges for pool monitoring
        meterRegistry.gauge("dt_warm_pool_base_size", basePool) { it.size.toDouble() }
        meterRegistry.gauge("dt_warm_pool_base_target", this) { basePoolSize.toDouble() }
        meterRegistry.gauge("dt_warm_pool_spawning", spawningCount) { it.get().toDouble() }
        meterRegistry.gauge("dt_warm_pool_module_containers", used) { synchronized(used) { it.size }.toDouble() }

        if (!runtimeRoleConfig.ownsPipelineRuntime()) {
            LOG.infof("WarmContainerPool startup skipped for runtime role %s", runtimeRoleConfig.role)
            return
        }
        if (pods.enabled) {
            if (allowNetwork) LOG.warn("dataturntable.docker.allow-network has no effect on Kubernetes: modules never have a network there")
            io.submit { runCatching { pods.removeLeftovers() }.onFailure { LOG.warnf("Could not look for left-over module pods: %s", it.message) }; fillAtStart() }
        } else fillAtStart()
    }

    private fun fillAtStart() {
        if (!poolEnabled) { LOG.info("WarmContainerPool disabled"); return }
        LOG.infof("WarmContainerPool: pre-warming %d base containers", basePoolSize)
        repeat(basePoolSize) { io.submit { spawnIntoBase() } }
    }

    /**
     * Implements `onStop` for this source unit.
     */
    fun onStop(@Observes ev: ShutdownEvent) {
        drainAndDestroy(basePool)
        synchronized(used) { used.toList().also { used.clear() } }.forEach { it.destroy() }
        io.shutdownNow()
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * A ready container for a job of [tenantId], or null: one the tenant used before with the same
     * [requirements], or without requirements a fresh one from the base pool.
     */
    fun acquire(requirements: String, tenantId: UUID?): WarmContainer? {
        if (!poolEnabled) return null
        val container = takeUsed(requirements, tenantId)
            ?: (if (requirements.isBlank()) basePool.poll().also { ensureBasePool() } else null)?.also { it.tenantId = tenantId }
        val outcome = if (container == null) "miss" else if (container.alive) "hit" else "dead"
        pipelineMetrics.poolAcquireCounter(outcome).increment()
        return container?.takeIf { it.alive }
    }

    private fun takeUsed(requirements: String, tenantId: UUID?): WarmContainer? = synchronized(used) {
        val index = used.indexOfLast { it.tenantId == tenantId && it.requirements == requirements }
        if (tenantId == null || index < 0) null else used.removeAt(index)
    }

    /** Keeps [container] for the next job of its tenant, or discards it: unhealthy, or no tenant. */
    fun release(container: WarmContainer, healthy: Boolean) {
        if (!healthy || !container.alive || container.tenantId == null) return container.destroy()
        val surplus = synchronized(used) {
            used.addLast(container)
            val same = used.filter { it.tenantId == container.tenantId && it.requirements == container.requirements }
            val drop = same.dropLast(moduleCacheMax).toMutableList()
            used.removeAll(drop)
            while (used.size > usedMax) drop += used.removeFirst()
            drop
        }
        surplus.forEach { it.destroy() }
    }

    /**
     * Pure policy seam (NFR-S3). A warm container keeps its network mode for its whole life and
     * runs many jobs, so it gets one only where the deployment allows module egress at all
     * (`allow-network`). Installing requirements never needs it: they come from
     * [ModuleDependencyCache], installed beforehand in a separate container.
     */
    internal fun needsNetwork(requirements: String): Boolean = allowNetwork && requirements.isNotBlank()

    /**
     * Spawns a warm container with [requirements] available (installing them first if this is
     * the first time they are needed). Blocks until it signals "__READY__"; null on failure.
     */
    fun spawn(requirements: String = "", readyTimeoutSeconds: Long = 120): WarmContainer? {
        if (!poolEnabled) return null
        val name = "dt-warm-${UUID.randomUUID().toString().take(8)}"
        val runnerB64 = buildRunnerB64()

        val needsNetwork = needsNetwork(requirements)
        // MOD-05: requirements come pre-installed from a read-only volume; the container itself
        // never installs anything. A failed install leaves the module to the ephemeral path,
        // which reports pip's output with the failed run.
        val packages = if (requirements.isBlank()) null else try {
            dependencyCache.ensure(requirements)
        } catch (e: Exception) {
            LOG.warnf("Not spawning warm container for %s: %s", requirements.take(60), e.message)
            return null
        }

        val args = mutableListOf(
            "docker", "run", "-i", "--rm", "--name", name,
            "--network", if (needsNetwork) "bridge" else "none",
            "--user", "1000:1000",
            "--read-only",
            "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges:true",
            "--pids-limit", "128",
            "--ulimit", "nofile=1024:1024",
            "--tmpfs", "/tmp:size=256m",
            "--cpu-shares", (cpuLimit.toDouble() * 1024).toInt().toString(),
            "--memory", memoryLimit,
            "-e", "__DT_RUNNER__=$runnerB64",
        )
        packages?.let { args.addAll(dependencyCache.mountArgs(it)) }
        args.addAll(listOf(
            baseImage,
            "python3", "-c",
            "import base64,os; exec(base64.b64decode(os.environ['__DT_RUNNER__']).decode())",
        ))

        return try {
            val proc    = if (pods.enabled) pods.start(name, String(Base64.getDecoder().decode(runnerB64)), podLimits(), packages) else ProcessBuilder(args).start()
            val writer  = PrintWriter(proc.outputStream, true)
            val reader  = BufferedReader(InputStreamReader(proc.inputStream))

            // Drain stderr so the container doesn't block on a full pipe buffer
            io.submit { proc.errorStream.bufferedReader().forEachLine { _ -> } }

            // Wait for __READY__ (pip install can be slow for heavy packages)
            val readyLine = io.submit<String?> { reader.readLine() }
                .get(readyTimeoutSeconds, TimeUnit.SECONDS)

            if (readyLine != "__READY__") {
                LOG.warnf("Warm container %s sent unexpected ready signal: %s", name, readyLine)
                proc.destroyForcibly()
                return null
            }
            LOG.debugf("Warm container ready: %s (reqs: %s)", name,
                if (requirements.isBlank()) "none" else requirements.take(60))
            WarmContainer(name, proc, writer, reader, requirements)
        } catch (e: Exception) {
            LOG.warnf("Failed to spawn warm container %s: %s", name, e.message)
            null
        }
    }

    // ── Internal helpers ───────────────────────────────────────────────────────

    private fun podLimits() = ExecutionLimits(cpuCores = cpuLimit.toDouble(), memoryMiB = memoryMiB(memoryLimit))

    /**
     * Initializes, connects, or acquires the named runtime resource.
     */
    private fun spawnIntoBase() {
        spawningCount.incrementAndGet()
        try {
            val c = spawn("")
            if (c != null) basePool.offer(c)
            else LOG.warn("Failed to pre-warm a base container")
        } finally {
            spawningCount.decrementAndGet()
        }
    }

    /**
     * Implements `ensureBasePool` for this source unit.
     */
    private fun ensureBasePool() {
        // Account for containers currently being spawned to avoid over-spawning
        val effective = basePool.size + spawningCount.get()
        val deficit = basePoolSize - effective
        if (deficit > 0) repeat(deficit) { io.submit { spawnIntoBase() } }
    }

    /**
     * Implements `drainAndDestroy` for this source unit.
     */
    private fun drainAndDestroy(pool: ConcurrentLinkedDeque<WarmContainer>) {
        while (pool.isNotEmpty()) pool.poll()?.destroy()
    }

    /**
     * Build the base64-encoded Python runner that runs inside every warm container.
     *
     * Startup:
     *   1. Requirements are already on PYTHONPATH, from ModuleDependencyCache's read-only volume.
     *   2. Write "__READY__\n" to stdout.
     *
     * Job loop (one JSON line per job from stdin):
     *   - Run a subprocess that reads the job from its stdin (MODULE_BOOTSTRAP).
     *   - Pass `__QUERY__:` lines of the module on to the platform and the answers back.
     *   - Write one JSON result line to stdout.
     */
    private fun buildRunnerB64(): String {
        // Using trimIndent + raw strings so indentation doesn't end up in the Python.
        val script = """
import sys, json, os, base64, subprocess, threading

sys.stdout.write('__READY__\n')
sys.stdout.flush()

_BOOT = base64.b64decode('${Base64.getEncoder().encodeToString(MODULE_BOOTSTRAP.toByteArray())}').decode()

def _run(job):
    p = subprocess.Popen([sys.executable, '-c', _BOOT], text=True,
                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    timed_out = threading.Event()
    timer = threading.Timer(job.get('timeout', 300), lambda: (timed_out.set(), p.kill()))
    timer.start()
    err = []
    reader = threading.Thread(target=lambda: err.append(p.stderr.read()), daemon=True)
    reader.start()

    def feed(line):
        try:
            p.stdin.write(line)
            p.stdin.flush()
        except (BrokenPipeError, OSError):
            pass

    feeder = threading.Thread(target=feed, args=(json.dumps(job) + '\n',), daemon=True)
    feeder.start()
    out = []
    for line in p.stdout:
        if line.startswith('__QUERY__:'):
            sys.stdout.write(line if line.endswith('\n') else line + '\n')
            sys.stdout.flush()
            feed(sys.stdin.readline())
        else:
            out.append(line)
    p.wait()
    timer.cancel()
    reader.join(5)
    if timed_out.is_set():
        return {'stdout': '', 'stderr': 'Module timed out', 'exit_code': 124}
    return {'stdout': ''.join(out), 'stderr': ''.join(err), 'exit_code': p.returncode}

for _line in iter(sys.stdin.readline, ''):
    _s = _line.strip()
    if not _s:
        continue
    if _s == '__EXIT__':
        break
    try:
        _result = _run(json.loads(_s))
    except Exception as _e:
        _result = {'stdout': '', 'stderr': str(_e), 'exit_code': 1}
    sys.stdout.write(json.dumps(_result) + '\n')
    sys.stdout.flush()
""".trimIndent()
        return Base64.getEncoder().encodeToString(script.toByteArray())
    }

    internal companion object {
        /** `python3 -c` argument that runs [script]; encoded, because Windows mangles quotes in arguments. */
        fun decodeAndRun(script: String): String =
            "import base64; exec(base64.b64decode('${Base64.getEncoder().encodeToString(script.toByteArray())}').decode())"
    }
}

/**
 * First thing a module process runs: reads its job, one JSON line, from stdin and executes the
 * module script. stdin stays open for the answers to `query_fn`.
 */
internal val MODULE_BOOTSTRAP = """
import sys, json, os, base64
_DT_JOB = json.loads(sys.stdin.readline())
_DT_ENV = _DT_JOB.get('env', {})
os.environ.update({k: v for k, v in _DT_ENV.items() if len(v.encode()) < 100000})
exec(base64.b64decode(_DT_JOB['code']).decode())
""".trimIndent()
