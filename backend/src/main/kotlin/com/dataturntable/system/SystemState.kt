package com.dataturntable.system

import com.dataturntable.json.JsonObjectMappers
import io.quarkus.narayana.jta.QuarkusTransaction
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import java.time.Instant

@Entity
@Table(name = "system_state")
class SystemState {
    @Id @Column(name = "name", length = 100) var key: String = ""
    @Column(name = "document", nullable = false, columnDefinition = "TEXT") var value: String = "{}"
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now()
}

/** JSON documents of the installation. Every call is a transaction of its own. */
@ApplicationScoped
class SystemStateStore(private val em: EntityManager) {
    private val json = JsonObjectMappers.create()

    fun read(key: String): Map<String, Any?> = QuarkusTransaction.requiringNew().call { em.find(SystemState::class.java, key)?.let(::parse).orEmpty() }

    /** [change] gets the current document and returns the new one, or null to leave it; replicas take turns. */
    fun update(key: String, change: (Map<String, Any?>) -> Map<String, Any?>?): Boolean = QuarkusTransaction.requiringNew().call {
        val row = em.find(SystemState::class.java, key, LockModeType.PESSIMISTIC_WRITE)
        val next = change(row?.let(::parse).orEmpty()) ?: return@call false
        val target = row ?: SystemState().also { it.key = key; em.persist(it) }
        target.value = json.writeValueAsString(next)
        target.updatedAt = Instant.now()
        true
    }

    @Suppress("UNCHECKED_CAST")
    private fun parse(row: SystemState) = json.readValue(row.value, Map::class.java) as Map<String, Any?>
}
