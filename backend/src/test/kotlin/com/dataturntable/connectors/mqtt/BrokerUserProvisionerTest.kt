package com.dataturntable.connectors.mqtt

import com.dataturntable.connectors.mqtt.BrokerUserProvisioner.BrokerUser
import com.dataturntable.connectors.mqtt.BrokerUserProvisioner.Mosquitto
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttSecurityException
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.MountableFile
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The bundled broker as it is delivered (`docker/helm/files/mosquitto`), without anonymous access (CON-12). */
class BrokerUserProvisionerTest {
    private class Broker : GenericContainer<Broker>("eclipse-mosquitto:2.0.22") {
        val url get() = "mqtt://$host:${getMappedPort(1883)}"
        val tcp get() = url.replace("mqtt:", "tcp:")
    }

    private fun broker() = Broker().withExposedPorts(1883).withEnv("MQTT_ADMIN_PASSWORD", "admin-pw").withCommand("/bin/sh", "/mosquitto/start.sh").apply {
        listOf("mosquitto.conf" to "config/mosquitto.conf", "start.sh" to "start.sh").forEach { (from, to) ->
            withCopyFileToContainer(MountableFile.forHostPath(Path.of("../docker/helm/files/mosquitto/$from")), "/mosquitto/$to")
        }
        start()
    }

    private fun connect(broker: Broker, user: String?, password: String = "pw") = MqttClient(broker.tcp, "t-${UUID.randomUUID()}", MemoryPersistence()).apply {
        connect(MqttConnectOptions().apply { if (user != null) { userName = user; this.password = password.toCharArray() } })
    }

    private fun apply(broker: Broker, vararg users: BrokerUser) = Mosquitto(broker.url, "dataturntable-admin", "admin-pw").use { it.apply(users.toList()) }

    @Test
    @EnabledIf("com.dataturntable.test.DockerAvailability#available")
    fun `the broker accepts exactly the platform's users on their topics`() {
        broker().use { broker ->
            assertThrows(MqttSecurityException::class.java) { connect(broker, null) }
            val a = BrokerUser("a", "pw", listOf("tenants/a/#"), "1"); val b = BrokerUser("b", "pw", listOf("tenants/b/#"), "1")
            assertEquals(2, apply(broker, a, b))
            assertEquals(0, apply(broker, a, b), "nothing to do the second time")
            assertThrows(MqttSecurityException::class.java) { connect(broker, "a", "wrong") }

            val received = LinkedBlockingQueue<String>()
            val reader = connect(broker, "a"); val writer = connect(broker, "a"); val other = connect(broker, "b")
            reader.subscribe("tenants/a/+") { topic, _ -> received += topic }
            assertThrows(MqttException::class.java) { reader.subscribe("tenants/b/#") }
            assertThrows(MqttException::class.java) { reader.subscribe("#") }
            other.publish("tenants/a/1", "x".toByteArray(), 1, false)
            writer.publish("tenants/a/2", "x".toByteArray(), 1, false)
            assertEquals("tenants/a/2", received.poll(5, TimeUnit.SECONDS), "a message of another tenant is not delivered")

            assertEquals(2, apply(broker, a.copy(password = "new", version = "2")), "one changed, one removed")
            assertThrows(MqttSecurityException::class.java) { connect(broker, "a") }
            assertThrows(MqttSecurityException::class.java) { connect(broker, "b") }
            connect(broker, "a", "new").disconnect()
            received.clear()
            assertNull(received.poll(200, TimeUnit.MILLISECONDS))
            listOf(reader, writer, other).forEach { assertFalse(it.isConnected, "sessions of changed users end") }
        }
    }

    @Test
    fun `topic filters are checked`() {
        listOf("a", "a/#", "#", "+/b", "a/+/c").forEach { assertTrue(BrokerUserProvisioner.isValidTopic(it), it) }
        listOf("", "a#", "#/a", "a+/b", "\$CONTROL/#", "\$SYS/#", "a\n").forEach { assertFalse(BrokerUserProvisioner.isValidTopic(it), it) }
    }
}
