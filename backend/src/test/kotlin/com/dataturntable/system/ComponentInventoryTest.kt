package com.dataturntable.system

import com.dataturntable.json.JsonObjectMappers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ComponentInventoryTest {
    private val inventory = ComponentInventory()
    private val json = JsonObjectMappers.create()

    private fun container(service: String, state: String, image: String = "repo/$service:1.2", restarts: Int = 0, policy: String = "unless-stopped") =
        """{"RestartCount":$restarts,"State":$state,"Config":{"Image":"$image","Env":["PASSWORD=x"],"Labels":{"com.docker.compose.service":"$service"}},"HostConfig":{"RestartPolicy":{"Name":"$policy"}}}"""

    @Test
    fun `containers become components`() {
        val found = inventory.fromCompose(json.readTree(listOf(
            container("kafka", """{"Running":true,"Status":"running","Health":{"Status":"healthy"}}""", restarts = 2),
            container("db", """{"Running":true,"Status":"running","Health":{"Status":"unhealthy"}}"""),
            container("api", """{"Running":true,"Status":"running","Health":{"Status":"healthy"}}""", "api@sha256:0123456789abcdef"),
            container("api", """{"Running":true,"Status":"running","Health":{"Status":"starting"}}""", "api@sha256:0123456789abcdef"),
            container("job", """{"Running":false,"Status":"exited","ExitCode":0}""", policy = "no"),
            container("loki", """{"Running":false,"Status":"exited","ExitCode":137}"""),
        ).toString())).associateBy { it.name }
        assertEquals(ComponentInventory.Component("kafka", "kafka:1.2", "OK", null, 1, 1, 2), found["kafka"])
        assertEquals("DOWN" to "unhealthy", found["db"]!!.let { it.state to it.detail })
        assertEquals(ComponentInventory.Component("api", "api@0123456789ab", "STARTING", null, 1, 2, 0), found["api"])
        assertEquals("DONE", found["job"]!!.state)
        assertEquals("DOWN" to "exited (137)", found["loki"]!!.let { it.state to it.detail })
    }

    @Test
    fun `workloads become components`() {
        val found = inventory.fromKubernetes(json.readTree("""{"items":[
            {"metadata":{"name":"api"},"spec":{"replicas":2,"template":{"spec":{"containers":[{"image":"r/api:3"}]}}},"status":{"readyReplicas":1}},
            {"metadata":{"name":"agent"},"spec":{"template":{"spec":{"containers":[{"image":"agent:1"}]}}},"status":{"desiredNumberScheduled":3,"numberReady":3}},
            {"metadata":{"name":"down"},"spec":{"replicas":1,"template":{"spec":{"containers":[{"image":"x"}]}}},"status":{}}]}"""))
        assertEquals(listOf("STARTING", "OK", "DOWN"), found.map { it.state })
        assertEquals("api:3", found.first().version)
    }
}
