package com.dataturntable.connectors.websocket

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.connectors.Connector
import com.dataturntable.security.EncryptionUtils
import com.dataturntable.test.TestAuthHelpers
import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.arc.ClientProxy
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@QuarkusTest
class WebSocketConnectionManagerTest {
    @Inject lateinit var proxy: WebSocketConnectionManager
    @Inject lateinit var em: EntityManager

    /** Just enough of RFC 6455: short frames, answers pings and closes. */
    private class Server(private val answersPings: Boolean = true) : AutoCloseable {
        private val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val clients = CopyOnWriteArrayList<Socket>()
        val url = "ws://127.0.0.1:${socket.localPort}"
        val connections = AtomicInteger()
        val pings = AtomicInteger()
        val received = CopyOnWriteArrayList<String>()

        init {
            thread(isDaemon = true) { while (!socket.isClosed) runCatching { socket.accept().let { s -> clients += s; thread(isDaemon = true) { runCatching { serve(s) } } } } }
        }

        private fun serve(client: Socket) {
            val input = DataInputStream(client.getInputStream()); val output = client.getOutputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.readByte().toInt().toChar())
            val key = Regex("Sec-WebSocket-Key: (.*)\r", RegexOption.IGNORE_CASE).find(head)!!.groupValues[1]
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray()))
            output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            connections.incrementAndGet()
            while (true) {
                val opcode = input.readUnsignedByte() and 0x0f
                val mask = ByteArray(4); val payload = ByteArray(input.readUnsignedByte() and 0x7f)
                input.readFully(mask); input.readFully(payload)
                payload.indices.forEach { payload[it] = (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
                fun reply(code: Int) = output.write(byteArrayOf((0x80 or code).toByte(), payload.size.toByte()) + payload)
                when (opcode) {
                    1 -> received += String(payload)
                    8 -> { reply(8); client.close(); return }
                    9 -> { pings.incrementAndGet(); if (answersPings) reply(10) }
                }
            }
        }

        fun dropClients() = clients.forEach { it.close() }
        override fun close() { socket.close(); dropClients() }
    }

    /** The bean itself: background work is off in tests, and only here connections are opened. */
    private val manager by lazy { ClientProxy.unwrap(proxy) }
    private lateinit var roleInTests: RuntimeRoleConfig
    private lateinit var tenantId: String
    private val created = mutableListOf<UUID>()

    @BeforeEach
    fun setUp() {
        roleInTests = manager.runtimeRoleConfig
        manager.runtimeRoleConfig = RuntimeRoleConfig("all", true)
        tenantId = given().header("Authorization", "Bearer ${TestAuthHelpers.createAdminToken()}").get("/api/internal/v1/tenants").then().statusCode(200).extract().jsonPath().getString("[0].id")
    }

    @AfterEach
    fun tearDown() {
        manager.runtimeRoleConfig = roleInTests
        created.forEach(manager::disconnectConnector)
        QuarkusTransaction.requiringNew().run { created.forEach { id -> em.find(Connector::class.java, id)?.let(em::remove) } }
    }

    private fun connector(url: String, direction: Connector.Direction): UUID = QuarkusTransaction.requiringNew().call {
        Connector().apply {
            tenant = em.find(com.dataturntable.tenant.Tenant::class.java, UUID.fromString(tenantId))
            name = "ws ${UUID.randomUUID()}"; connectorType = Connector.ConnectorType.WEBSOCKET; this.direction = direction
            config = EncryptionUtils.encrypt(ObjectMapper().writeValueAsString(mapOf("url" to url))); isActive = true; createdAt = Instant.now()
        }.also { em.persist(it) }.id!!
    }.also { created += it }

    private fun eventually(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000
        while (!condition()) { assertTrue(System.nanoTime() < end, what); Thread.sleep(20) }
    }

    /** `send` once used any open socket, so output could reach the server of another tenant. */
    @Test
    fun `output goes to the connector's own server, never over another connector's socket`() {
        Server().use { other -> Server().use { own ->
            manager.refreshConnector(connector(other.url, Connector.Direction.INPUT))
            eventually("input connected") { other.connections.get() == 1 }
            manager.send(connector(own.url, Connector.Direction.OUTPUT), mapOf("url" to own.url), """{"v":1}""")
            eventually("output received") { own.received.toList() == listOf("""{"v":1}""") }
            assertTrue(other.received.isEmpty())
        } }
    }

    @Test
    fun `a live connection survives the periodic check, a dead or closed one is replaced`() {
        Server().use { server ->
            val id = connector(server.url, Connector.Direction.INPUT)
            repeat(6) { round -> manager.refreshConnector(id); eventually("pinged") { server.pings.get() == round } }
            assertEquals(1, server.connections.get())
            server.dropClients()
            eventually("reconnected by itself") { server.connections.get() >= 2 }
        }
        Server(answersPings = false).use { silent ->
            val id = connector(silent.url, Connector.Direction.INPUT)
            repeat(4) { manager.refreshConnector(id) }
            assertEquals(1, silent.connections.get())
            manager.refreshConnector(id)
            eventually("replaced after unanswered pings") { silent.connections.get() == 2 }
        }
    }
}
