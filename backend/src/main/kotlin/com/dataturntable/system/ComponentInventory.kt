package com.dataturntable.system

import com.dataturntable.json.JsonObjectMappers
import com.fasterxml.jackson.databind.JsonNode
import jakarta.enterprise.context.ApplicationScoped
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** The bundled components as the container platform sees them: Docker Compose or Kubernetes (OPS-01). */
@ApplicationScoped
class ComponentInventory {
    /** [state]: OK, STARTING, DOWN or DONE (a job that has finished). */
    data class Component(val name: String, val version: String, val state: String, val detail: String?, val ready: Int, val wanted: Int, val restarts: Int?)

    data class Inventory(val platform: String, val components: List<Component>, val error: String?)

    private val json = JsonObjectMappers.create()

    fun read(): Inventory {
        val kubernetes = KubernetesApi.available
        val platform = if (kubernetes) "Kubernetes" else "Docker Compose"
        return try {
            Inventory(platform, (if (kubernetes) kubernetes() else compose()).sortedBy { it.name }, null)
        } catch (e: Exception) {
            Inventory(platform, emptyList(), e.message ?: e.javaClass.simpleName)
        }
    }

    // ── Docker Compose ───────────────────────────────────────────────────────

    private fun docker(vararg arguments: String): String {
        val process = ProcessBuilder(listOf("docker") + arguments).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0) { "Docker does not answer" }
        return output.trim()
    }

    private fun compose(): List<Component> {
        val project = docker("inspect", "--format", "{{index .Config.Labels \"com.docker.compose.project\"}}", InetAddress.getLocalHost().hostName)
        check(project.isNotEmpty()) { "The control API does not run in a Compose project" }
        val ids = docker("ps", "--all", "--quiet", "--filter", "label=com.docker.compose.project=$project").lines()
        return fromCompose(json.readTree(docker("inspect", *ids.toTypedArray())))
    }

    /** From `docker inspect`; only these fields leave this class, as the rest contains passwords. */
    internal fun fromCompose(containers: JsonNode): List<Component> = containers.groupBy { it.at("/Config/Labels").path("com.docker.compose.service").asText() }.map { (service, replicas) ->
        val states = replicas.map { container ->
            val state = container.path("State")
            when {
                state.path("Running").asBoolean() -> when (state.at("/Health/Status").asText()) { "starting" -> "STARTING"; "unhealthy" -> "DOWN"; else -> "OK" }
                state.path("Status").asText() == "restarting" -> "DOWN"
                state.path("ExitCode").asInt() == 0 && container.at("/HostConfig/RestartPolicy/Name").asText() in setOf("", "no") -> "DONE"
                else -> "DOWN"
            }
        }
        val bad = replicas[states.indexOfFirst { it == "DOWN" }.coerceAtLeast(0)].path("State")
        Component(service, version(replicas.first().at("/Config/Image").asText()), worst(states),
            if ("DOWN" !in states) null else if (bad.at("/Health/Status").asText() == "unhealthy") "unhealthy" else "${bad.path("Status").asText()} (${bad.path("ExitCode").asInt()})",
            states.count { it == "OK" || it == "DONE" }, replicas.size, replicas.sumOf { it.path("RestartCount").asInt() })
    }

    private fun worst(states: List<String>) = listOf("DOWN", "STARTING", "OK", "DONE").first { it in states }

    private fun version(image: String): String = image.substringAfterLast('/').let { if ('@' in it) it.substringBefore('@') + "@" + it.substringAfter(':').take(12) else it }

    // ── Kubernetes ───────────────────────────────────────────────────────────

    /** Needs a service account that may list workloads (`docker/helm/templates/backend.yaml`). */
    private fun kubernetes(): List<Component> {
        return listOf("deployments", "statefulsets", "daemonsets").flatMap { kind ->
            fromKubernetes(KubernetesApi.request("GET", "/apis/apps/v1/namespaces/${KubernetesApi.namespace}/$kind") ?: error("Kubernetes does not know $kind"))
        }
    }

    internal fun fromKubernetes(workloads: JsonNode): List<Component> = workloads.path("items").map { item ->
        val status = item.path("status")
        val wanted = if (item.path("spec").has("replicas")) item.at("/spec/replicas").asInt() else status.path("desiredNumberScheduled").asInt()
        val ready = if (status.has("numberReady")) status.path("numberReady").asInt() else status.path("readyReplicas").asInt()
        Component(item.at("/metadata/name").asText(), version(item.at("/spec/template/spec/containers/0/image").asText()),
            if (ready >= wanted) "OK" else if (ready > 0) "STARTING" else "DOWN", null, ready, wanted, null)
    }
}
