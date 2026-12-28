package com.dataturntable.connectors.mqtt

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.connectors.AfterCommit
import com.dataturntable.connectors.BrokerCredential
import com.dataturntable.json.JsonObjectMappers
import com.dataturntable.security.EncryptionUtils
import com.fasterxml.jackson.databind.JsonNode
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.jboss.logging.Logger
import java.time.Instant
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps the users of the bundled Mosquitto equal to the platform's broker credentials (CON-12),
 * through the control topic of its dynamic security plugin. The database is the truth: a broker
 * that lost its state or was offline during a change is brought up to date by the next run.
 */
@ApplicationScoped
class BrokerUserProvisioner(
    private val em: EntityManager,
    private val role: RuntimeRoleConfig,
    private val afterCommit: AfterCommit,
    @param:ConfigProperty(name = "dataturntable.mqtt.integrated.internal-broker-url") private val brokerUrl: String,
    @param:ConfigProperty(name = "dataturntable.mqtt.integrated.admin-username") private val adminUsername: String,
    @param:ConfigProperty(name = "dataturntable.mqtt.integrated.admin-password") private val adminPassword: Optional<String>,
) {
    /** A broker user as it should be; [version] tells whether the broker has this state already. */
    data class BrokerUser(val username: String, val password: String, val topics: List<String>, val version: String)

    data class State(val enabled: Boolean, val lastSuccess: Instant?, val lastError: String?)

    private val log = Logger.getLogger(BrokerUserProvisioner::class.java)
    private val json = JsonObjectMappers.create()
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "broker-users").apply { isDaemon = true } }
    @Volatile private var lastSuccess: Instant? = null
    @Volatile private var lastError: String? = null

    val enabled: Boolean get() = role.isControlApi() && adminPassword.filter { it.isNotBlank() }.isPresent

    fun state() = State(enabled, lastSuccess, lastError)

    fun isReserved(username: String) = username == adminUsername

    /** Transfers a change once the current transaction is committed. */
    fun onChanged() {
        if (enabled) afterCommit.run { executor.execute(::transfer) }
    }

    @Scheduled(every = "30s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun periodic() {
        if (enabled && role.backgroundEnabled()) executor.submit(::transfer).get()
    }

    private fun transfer() {
        try {
            val users = QuarkusTransaction.requiringNew().call(::desired)
            val changes = Mosquitto(brokerUrl, adminUsername, adminPassword.get()).use { it.apply(users) }
            if (changes > 0) log.infof("Broker users transferred to %s: %d change(s)", brokerUrl, changes)
            if (lastError != null) log.info("Broker users can be transferred again")
            lastSuccess = Instant.now(); lastError = null
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            if (reason != lastError) log.warnf("Broker users could not be transferred to %s: %s", brokerUrl, reason)
            lastError = reason
        }
    }

    private fun desired(): List<BrokerUser> =
        em.createQuery("SELECT b FROM BrokerCredential b WHERE b.isActive = true ORDER BY b.createdAt, b.id", BrokerCredential::class.java).resultList
            .groupBy { it.username!! }.mapNotNull { (username, same) ->
                if (same.size > 1) log.warnf("Broker user name %s exists %d times; only the oldest one is transferred", username, same.size)
                val credential = same.first()
                if (isReserved(username)) null
                else BrokerUser(username, EncryptionUtils.decrypt(credential.passwordEncrypted!!), json.readTree(credential.allowedTopics).map { it.asText() },
                    "${credential.id}:${credential.updatedAt?.toEpochMilli()}")
            }

    @PreDestroy
    fun stop() {
        executor.shutdownNow()
    }

    /** One signed-in session with the broker's control topic. */
    internal class Mosquitto(url: String, username: String, password: String) : AutoCloseable {
        private val json = JsonObjectMappers.create()
        private val client = MqttClient(url.replaceFirst("mqtt://", "tcp://").replaceFirst("mqtts://", "ssl://"), "dt-users-${UUID.randomUUID()}", MemoryPersistence())
        @Volatile private var pending = CompletableFuture<JsonNode>()

        init {
            client.timeToWait = TIMEOUT_SECONDS * 1000
            try {
                client.connect(MqttConnectOptions().apply { userName = username; this.password = password.toCharArray(); connectionTimeout = TIMEOUT_SECONDS.toInt(); isCleanSession = true })
                client.subscribe("$CONTROL/response", 1) { _, message -> pending.complete(json.readTree(message.payload)) }
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        private fun send(commands: List<Map<String, Any?>>): List<JsonNode> {
            pending = CompletableFuture()
            client.publish(CONTROL, MqttMessage(json.writeValueAsBytes(mapOf("commands" to commands))).apply { qos = 1 })
            val responses = pending.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).path("responses").toList()
            responses.firstOrNull { it.has("error") }?.let { throw IllegalStateException("${it.path("command").asText()}: ${it.path("error").asText()}") }
            return responses
        }

        /** Returns the number of users added, changed or removed. Users this class did not create stay untouched. */
        fun apply(wanted: List<BrokerUser>): Int {
            val (clients, roles, defaults) = send(listOf(mapOf("command" to "listClients", "verbose" to true), mapOf("command" to "listRoles"), mapOf("command" to "getDefaultACLAccess")))
                .map { it.path("data") }
            val present = clients.path("clients").filter { it.path("textname").asText() == OWNER }.associate { it.path("username").asText() to it.path("textdescription").asText() }
            val foreign = clients.path("clients").map { it.path("username").asText() }.toSet() - present.keys
            val existingRoles = roles.path("roles").map { it.asText() }.toSet()
            val users = wanted.filter { it.username !in foreign }.associateBy { it.username }

            val commands = mutableListOf<Map<String, Any?>>()
            // A subscription from before a change must not keep delivering.
            if (defaults.path("acls").any { it.path("acltype").asText() == "publishClientReceive" && it.path("allow").asBoolean() }) {
                commands += mapOf("command" to "setDefaultACLAccess", "acls" to listOf(mapOf("acltype" to "publishClientReceive", "allow" to false)))
            }
            val outdated = present.keys.filter { users[it]?.version != present[it] }
            val missing = users.values.filter { present[it.username] != it.version }
            outdated.forEach { commands += mapOf("command" to "deleteClient", "username" to it) }
            (outdated + missing.map { it.username }).distinct().map(::roleOf).filter { it in existingRoles }.forEach { commands += mapOf("command" to "deleteRole", "rolename" to it) }
            missing.forEach { user ->
                commands += mapOf("command" to "createRole", "rolename" to roleOf(user.username), "acls" to user.topics.flatMap { topic ->
                    listOf("publishClientSend", "publishClientReceive", "subscribePattern").map { mapOf("acltype" to it, "topic" to topic, "allow" to true) }
                })
                commands += mapOf("command" to "createClient", "username" to user.username, "password" to user.password, "textname" to OWNER,
                    "textdescription" to user.version, "roles" to listOf(mapOf("rolename" to roleOf(user.username))))
            }
            if (commands.isNotEmpty()) send(commands)
            return (outdated + missing.map { it.username }).distinct().size
        }

        private fun roleOf(username: String) = "dt-$username"

        override fun close() {
            runCatching { client.disconnectForcibly(500, 500) }
            runCatching { client.close(true) }
        }

        private companion object {
            const val CONTROL = "\$CONTROL/dynamic-security/v1"
            const val OWNER = "dataturntable"
            const val TIMEOUT_SECONDS = 10L
        }
    }

    companion object {
        /** A valid subscription filter that does not reach the broker's own topics. */
        fun isValidTopic(filter: String): Boolean {
            val parts = filter.split('/')
            return filter.isNotEmpty() && filter.length <= 1000 && !filter.startsWith("$") && filter.none { it.isISOControl() } &&
                parts.withIndex().all { (i, part) -> (part == "+" || '+' !in part) && (part == "#" && i == parts.lastIndex || '#' !in part) }
        }
    }
}
