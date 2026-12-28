package com.dataturntable.engine

import com.dataturntable.execution.ExecutionLimits
import com.dataturntable.json.JsonObjectMappers
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.Base64

class KubernetesModulePodsTest {
    private val json = JsonObjectMappers.create()
    private val pods = KubernetesModulePods().apply { image = "python"; serviceAccount = "modules"; packagesClaim = "packages" }

    private fun program(pod: JsonNode): String =
        String(Base64.getDecoder().decode(pod.at("/spec/containers/0/command/2").asText().substringAfter("b64decode('").substringBefore("'")))

    @Test
    fun `a module pod has no rights, a read-only system and only its own packages`() {
        val pod: JsonNode = json.valueToTree(pods.modulePod("dt-P1-R1-db_load", "print(1)", ExecutionLimits(cpuCores = 0.5, memoryMiB = 256, temporaryDiskMiB = 64), "dt-pkgs-abc", emptyMap()))
        assertEquals("dt-p1-r1-db-load", pod.at("/metadata/name").asText())
        assertEquals("module-execution", pod.at("/metadata/labels/component").asText())
        val spec = pod.path("spec")
        assertFalse(spec.path("automountServiceAccountToken").asBoolean(true))
        assertTrue(spec.at("/securityContext/runAsNonRoot").asBoolean())
        val container = spec.at("/containers/0")
        assertTrue(container.at("/securityContext/readOnlyRootFilesystem").asBoolean())
        assertFalse(container.at("/securityContext/allowPrivilegeEscalation").asBoolean(true))
        assertEquals("ALL", container.at("/securityContext/capabilities/drop/0").asText())
        assertEquals("256Mi", container.at("/resources/limits/memory").asText())
        assertEquals("64Mi", spec.at("/volumes/0/emptyDir/sizeLimit").asText())
        assertEquals("dt-pkgs-abc", container.at("/volumeMounts/1/subPath").asText())
        assertTrue(container.at("/volumeMounts/1/readOnly").asBoolean())
        assertTrue("_dt_await_isolation()" in program(pod))
    }

    @Test
    fun `the pod that installs packages is told apart from modules, because it has a network`() {
        val pod: JsonNode = json.valueToTree(pods.installPod("dt-install-1", "dt-pkgs-abc", mapOf("DT_REQUIREMENTS" to "six"), 600))
        assertEquals("module-dependency-install", pod.at("/metadata/labels/component").asText())
        assertFalse("_dt_await_isolation" in program(pod))
        assertFalse(pod.at("/spec/containers/0/volumeMounts/1/readOnly").asBoolean())
    }

    @Test
    fun `a pod that cannot start is reported at once, one that still pulls its image is not`() {
        fun waiting(reason: String) = json.readTree("""{"phase":"Pending","containerStatuses":[{"state":{"waiting":{"reason":"$reason","message":"m"}}}]}""")
        assertEquals("ImagePullBackOff: m", pods.problem(waiting("ImagePullBackOff")))
        assertNull(pods.problem(waiting("ContainerCreating")))
    }

    @Test
    fun `a module does not run while the cluster API is reachable`() {
        val python = listOf("python3", "python").firstOrNull { name -> runCatching { ProcessBuilder(name, "--version").start().waitFor() == 0 }.getOrDefault(false) }
        assumeTrue(python != null)
        fun run(port: Int): Pair<Int, String> {
            val process = ProcessBuilder(python, "-c", KubernetesModulePods.START + KubernetesModulePods.AWAIT_ISOLATION + "print('ran')").apply {
                environment() += mapOf("KUBERNETES_SERVICE_HOST" to "127.0.0.1", "KUBERNETES_SERVICE_PORT" to "$port", "DT_PROBE_SECONDS" to "0.5")
            }.start()
            process.outputStream.use { it.write('\n'.code) }
            val output = process.inputStream.bufferedReader().readText().trim()
            return process.waitFor() to output
        }
        val port = ServerSocket(0).use { server -> assertEquals(78 to "", run(server.localPort)); server.localPort }
        assertEquals(0 to "ran", run(port))
    }

    @Test
    fun `memory limits are read in every notation Docker accepts`() {
        assertEquals(listOf(512, 2048, 512, 1), listOf("512m", "2g", "536870912", "1024k").map(::memoryMiB))
        assertThrows(IllegalArgumentException::class.java) { memoryMiB("much") }
    }
}
