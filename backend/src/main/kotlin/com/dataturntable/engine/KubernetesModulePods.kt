package com.dataturntable.engine

import com.dataturntable.execution.ExecutionBackendConfig
import com.dataturntable.execution.ExecutionLimits
import com.dataturntable.system.KubernetesApi
import com.fasterxml.jackson.databind.JsonNode
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.Base64
import java.util.UUID

/**
 * Runs modules as pods where the platform itself runs on Kubernetes (`dataturntable.execution.backend=kubernetes`);
 * [DockerService], [WarmContainerPool] and [ModuleDependencyCache] use it in place of `docker run`.
 *
 * A module pod has no network: the policy in `docker/helm/templates/modules.yaml` denies it.
 * Whether a policy has any effect depends on the cluster's network plugin, and it may apply only a moment
 * after the pod has started. Therefore each pod first waits until the Kubernetes API is out of its reach,
 * and runs nothing if it stays reachable.
 */
@ApplicationScoped
class KubernetesModulePods {
    private val log = Logger.getLogger(KubernetesModulePods::class.java)

    @Inject lateinit var backend: ExecutionBackendConfig

    @ConfigProperty(name = "dataturntable.docker.module.base-image", defaultValue = "python:3.14.7-slim-trixie")
    lateinit var image: String

    @ConfigProperty(name = "dataturntable.kubernetes.image-pull-policy", defaultValue = "IfNotPresent")
    var imagePullPolicy: String = "IfNotPresent"

    /** Has no rights in the cluster; it can carry the pull secret for [image]. */
    @ConfigProperty(name = "dataturntable.kubernetes.module-service-account", defaultValue = "dataturntable-modules")
    lateinit var serviceAccount: String

    /** Volume claim with the installed requirements, one directory per set. */
    @ConfigProperty(name = "dataturntable.kubernetes.packages-claim", defaultValue = "dataturntable-module-packages")
    lateinit var packagesClaim: String

    /** Includes pulling the image and, with autoscaling, adding a node. */
    @ConfigProperty(name = "dataturntable.kubernetes.start-timeout-seconds", defaultValue = "180")
    var startTimeoutSeconds: Long = 180

    @ConfigProperty(name = "dataturntable.kubernetes.require-network-isolation", defaultValue = "true")
    var requireNetworkIsolation: Boolean = true

    val enabled: Boolean get() = backend.backend == "kubernetes"

    private val podsPath: String get() = "/api/v1/namespaces/${KubernetesApi.namespace}/pods"

    /** This pod owns the module pods, so the cluster removes them together with it. */
    private val executor: JsonNode? by lazy { KubernetesApi.request("GET", "$podsPath/${System.getenv("HOSTNAME")}") }

    /** Starts `python3 -c` [program] in a pod of its own. [packages] is a directory from [install]. */
    fun start(name: String, program: String, limits: ExecutionLimits, packages: String?, env: Map<String, String> = emptyMap()): Process =
        start(modulePod(name, program, limits, packages, env))

    /** Installs [requirements] into the directory [target] of the packages volume, unless it holds them already. */
    fun install(target: String, requirements: List<String>, env: Map<String, String>, timeoutSeconds: Long): Process =
        start(installPod("dt-install-${UUID.randomUUID()}", target, env + ("DT_REQUIREMENTS" to requirements.joinToString("\n")), timeoutSeconds))

    private fun start(pod: Map<String, Any?>): Process {
        val name = (pod["metadata"] as Map<*, *>)["name"]
        val path = "$podsPath/$name"
        KubernetesApi.request("POST", podsPath, pod)
        try {
            awaitRunning(path)
            // The program waits for a first line, so nothing it writes is missed.
            return KubernetesPodProcess(path).also { it.outputStream.write('\n'.code) }
        } catch (e: Exception) {
            runCatching { KubernetesApi.request("DELETE", "$path?gracePeriodSeconds=0") }
            throw ModuleExecutionException("Could not start the module pod: ${e.message}", cause = e)
        }
    }

    private fun awaitRunning(path: String) {
        val deadline = System.nanoTime() + startTimeoutSeconds * 1_000_000_000
        while (true) {
            val status = (KubernetesApi.request("GET", path) ?: error("the pod was deleted")).path("status")
            if (status.path("phase").asText() == "Running") return
            problem(status)?.let { error(it) }
            check(System.nanoTime() < deadline) { waitingFor(status) }
            Thread.sleep(150)
        }
    }

    /** What keeps a pod from ever starting, or null. */
    internal fun problem(status: JsonNode): String? {
        val waiting = status.at("/containerStatuses/0/state/waiting")
        return when {
            status.path("phase").asText() in setOf("Failed", "Succeeded") -> "the pod ended at once: ${status.path("message").asText(status.path("reason").asText("no reason given"))}"
            waiting.path("reason").asText() in HOPELESS -> "${waiting.path("reason").asText()}: ${waiting.path("message").asText()}"
            else -> null
        }
    }

    private fun waitingFor(status: JsonNode): String {
        val blocked = status.path("conditions").firstOrNull { it.path("status").asText() == "False" && it.path("message").asText().isNotBlank() }
        return "it did not start within $startTimeoutSeconds seconds (${blocked?.path("message")?.asText() ?: status.path("phase").asText("no status")})"
    }

    /** Removes the module pods whose name starts with [prefix]; false if there are none. */
    fun remove(prefix: String): Boolean {
        val names = names("component=$MODULE").filter { it.startsWith(podName(prefix)) }
        names.forEach { KubernetesApi.request("DELETE", "$podsPath/$it?gracePeriodSeconds=0") }
        return names.isNotEmpty()
    }

    /** After a crash of only this container its module pods still exist, idle. */
    fun removeLeftovers() {
        val left = names("$EXECUTOR_LABEL=${System.getenv("HOSTNAME")}")
        left.forEach { runCatching { KubernetesApi.request("DELETE", "$podsPath/$it?gracePeriodSeconds=0") } }
        if (left.isNotEmpty()) log.infof("Removed %d module pods from before the restart", left.size)
    }

    private fun names(selector: String): List<String> =
        KubernetesApi.request("GET", "$podsPath?labelSelector=${selector.replace("=", "%3D")}")?.path("items")
            ?.map { it.at("/metadata/name").asText() }.orEmpty()

    // ── Pod specifications ───────────────────────────────────────────────────

    internal fun modulePod(name: String, program: String, limits: ExecutionLimits, packages: String?, env: Map<String, String>): Map<String, Any?> = pod(
        name = name, component = MODULE,
        program = START + (if (requireNetworkIsolation) AWAIT_ISOLATION else "") + program,
        env = env + mapOf("HOME" to "/tmp") + (if (packages == null) emptyMap() else mapOf("PYTHONPATH" to "${ModuleDependencyCache.MOUNT_PATH}/site")),
        cpu = limits.cpuCores.toString(), memoryMiB = limits.memoryMiB, temporaryDiskMiB = limits.temporaryDiskMiB,
        packages = packages?.let { mapOf("name" to "packages", "mountPath" to ModuleDependencyCache.MOUNT_PATH, "subPath" to it, "readOnly" to true) },
        deadlineSeconds = null,
    )

    internal fun installPod(name: String, target: String, env: Map<String, String>, timeoutSeconds: Long): Map<String, Any?> = pod(
        name = name, component = INSTALL, program = START + ModuleDependencyCache.INSTALLER,
        env = env + mapOf("HOME" to "/tmp", "TMPDIR" to "/tmp"), cpu = "1", memoryMiB = 1024, temporaryDiskMiB = 1024,
        packages = mapOf("name" to "packages", "mountPath" to "/pkgs", "subPath" to target),
        deadlineSeconds = timeoutSeconds + startTimeoutSeconds,
    )

    private fun pod(name: String, component: String, program: String, env: Map<String, String>, cpu: String, memoryMiB: Int, temporaryDiskMiB: Int,
                    packages: Map<String, Any>?, deadlineSeconds: Long?): Map<String, Any?> {
        val encoded = Base64.getEncoder().encodeToString(program.toByteArray())
        val container = mapOf(
            "name" to "module", "image" to image, "imagePullPolicy" to imagePullPolicy,
            "command" to listOf("python3", "-c", "import base64; exec(base64.b64decode('$encoded').decode())"),
            // stdinOnce ends the program when the executor is gone, so no module outlives it.
            "stdin" to true, "stdinOnce" to true,
            "env" to env.map { (key, value) -> mapOf("name" to key, "value" to value) },
            "resources" to mapOf(
                // Idle pods of the pool need little; reserving the limits would block a small cluster.
                "requests" to mapOf("cpu" to "50m", "memory" to "${minOf(128, memoryMiB)}Mi"),
                "limits" to mapOf("cpu" to cpu, "memory" to "${memoryMiB}Mi"),
            ),
            "securityContext" to mapOf("allowPrivilegeEscalation" to false, "readOnlyRootFilesystem" to true, "capabilities" to mapOf("drop" to listOf("ALL"))),
            "volumeMounts" to listOfNotNull(mapOf("name" to "tmp", "mountPath" to "/tmp"), packages),
        )
        return mapOf(
            "apiVersion" to "v1", "kind" to "Pod",
            "metadata" to mapOf(
                "name" to podName(name),
                // The network policies select the pods by these labels.
                "labels" to mapOf("app" to "dataturntable", "component" to component, EXECUTOR_LABEL to (System.getenv("HOSTNAME") ?: "unknown").take(63)),
                "ownerReferences" to listOfNotNull(owner()),
            ),
            "spec" to mapOf(
                "restartPolicy" to "Never", "serviceAccountName" to serviceAccount,
                "automountServiceAccountToken" to false, "enableServiceLinks" to false, "terminationGracePeriodSeconds" to 1,
                "securityContext" to mapOf("runAsNonRoot" to true, "runAsUser" to 1000, "runAsGroup" to 1000, "fsGroup" to 1000,
                    "fsGroupChangePolicy" to "OnRootMismatch", "seccompProfile" to mapOf("type" to "RuntimeDefault")),
                "containers" to listOf(container),
                "volumes" to listOfNotNull(
                    mapOf("name" to "tmp", "emptyDir" to mapOf("sizeLimit" to "${temporaryDiskMiB}Mi")),
                    packages?.let { mapOf("name" to "packages", "persistentVolumeClaim" to mapOf("claimName" to packagesClaim)) },
                ),
            ) + (if (deadlineSeconds == null) emptyMap() else mapOf("activeDeadlineSeconds" to deadlineSeconds)),
        )
    }

    private fun owner(): Map<String, Any>? = if (!KubernetesApi.available) null else executor?.let {
        mapOf("apiVersion" to "v1", "kind" to "Pod", "name" to it.at("/metadata/name").asText(), "uid" to it.at("/metadata/uid").asText())
    }

    /** Pod names allow fewer characters than container names. */
    internal fun podName(name: String): String = name.lowercase().replace(Regex("[^a-z0-9-]"), "-").take(200).trimEnd('-')

    internal companion object {
        const val MODULE = "module-execution"
        const val INSTALL = "module-dependency-install"
        const val EXECUTOR_LABEL = "dataturntable-executor"
        private val HOPELESS = setOf("ImagePullBackOff", "InvalidImageName", "ErrImageNeverPull", "CreateContainerConfigError", "CreateContainerError", "RunContainerError")

        const val START = "import sys\nsys.stdin.readline()\n"

        /** `DT_PROBE_SECONDS` exists so the script can be tested without waiting. */
        val AWAIT_ISOLATION = """
def _dt_await_isolation():
    import os, socket, time
    def reachable():
        try:
            socket.create_connection((os.environ['KUBERNETES_SERVICE_HOST'], int(os.environ['KUBERNETES_SERVICE_PORT'])), 1).close()
            return True
        except OSError:
            return False
    end = time.monotonic() + float(os.environ.get('DT_PROBE_SECONDS', '30'))
    while reachable():
        if time.monotonic() > end:
            sys.stderr.write('The cluster does not enforce network policies, so this module would have network access and was not run\n')
            sys.exit(78)
        time.sleep(0.2)
_dt_await_isolation()
""".trimStart()
    }
}
