package com.dataturntable.service

import com.dataturntable.audit.AuditService
import com.dataturntable.auth.User
import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.system.SystemStateStore
import com.dataturntable.tenant.Tenant
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import org.jboss.logging.Logger
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Removes a tenant with its data (DAT-09). What is in the platform database goes at once, by cascade; the
 * pipeline data follows after [GRACE], when messages under way are finished. The audit trail stays.
 */
@ApplicationScoped
class TenantRemovalService(
    private val em: EntityManager,
    private val state: SystemStateStore,
    private val grafana: GrafanaSyncService,
    private val pipelineData: PipelineDataService,
    private val audit: AuditService,
    private val role: RuntimeRoleConfig,
) {
    private val log = Logger.getLogger(TenantRemovalService::class.java)

    /** Within the caller's transaction. Accounts that belong to no other tenant are deleted too; returns how many. */
    fun remove(tenant: Tenant): Int {
        val tenantId = tenant.id!!
        // Written first and on its own: a tenant that still exists when its turn comes is left alone.
        state.update(KEY) { it + (tenantId.toString() to Instant.now().toString()) }
        val orphans = em.createQuery(
            "SELECT DISTINCT u FROM Membership m JOIN m.authUser u WHERE m.tenant.id = :tenant AND u.isSuperadmin = false " +
                "AND NOT EXISTS (SELECT 1 FROM Membership o WHERE o.authUser = u AND o.tenant.id <> :tenant)", User::class.java,
        ).setParameter("tenant", tenantId).resultList
        orphans.forEach { grafana.queueUserDeletion(it.id!!, it.email, it.firstName, it.lastName) }
        grafana.queueTenantDeletion(tenantId, tenant.name)
        em.flush()
        // By the foreign keys, not entity by entity.
        em.createNativeQuery("DELETE FROM tenants WHERE id = :id").setParameter("id", tenantId).executeUpdate()
        if (orphans.isNotEmpty()) em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", orphans.map { it.id }).executeUpdate()
        em.clear()
        return orphans.size
    }

    @Scheduled(every = "60s", delayed = "40s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun removeData() {
        if (role.backgroundEnabled() && role.isControlApi()) removeDue(Instant.now())
    }

    internal fun removeDue(now: Instant) {
        val due = state.read(KEY).filterValues { Instant.parse(it.toString()).isBefore(now.minus(GRACE)) }.keys
        for (id in due.map(UUID::fromString)) {
            try {
                val exists = QuarkusTransaction.requiringNew().call { em.find(Tenant::class.java, id) != null }
                if (!exists) {
                    pipelineData.removeTenant(id)
                    QuarkusTransaction.requiringNew().run {
                        audit.record(null, id, "identity.tenant.data_deleted", "tenant", id.toString(), mapOf("outcome" to "succeeded"))
                    }
                }
                state.update(KEY) { it - id.toString() }
            } catch (e: Exception) {
                log.errorf(e, "The data of the deleted tenant %s could not be removed; next attempt in a minute", id)
            }
        }
    }

    companion object {
        const val KEY = "tenant.removal"
        val GRACE: Duration = Duration.ofMinutes(10)
    }
}
