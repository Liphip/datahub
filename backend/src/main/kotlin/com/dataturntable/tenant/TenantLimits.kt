package com.dataturntable.tenant

import com.dataturntable.json.JsonObjectMappers
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType

/** Limits on what a tenant may create (OPS-05). A missing limit or 0 means unlimited. */
@ApplicationScoped
class TenantLimits(private val em: EntityManager) {
    private val json = JsonObjectMappers.create()

    /** The message for the caller when one more pipeline is too many, otherwise null. */
    fun pipelineProblem(tenant: Tenant): String? = problem(tenant, "maxPipelines", "pipelines", "SELECT COUNT(p) FROM Pipeline p WHERE p.tenant = :tenant")

    /** Counts people; the identities behind management keys are not users. */
    fun userProblem(tenant: Tenant): String? = problem(tenant, "maxUsers", "users", "SELECT COUNT(m) FROM Membership m WHERE m.tenant = :tenant AND m.authUser.isServiceAccount = false")

    private fun problem(tenant: Tenant, key: String, what: String, count: String): String? {
        val limit = tenant.quota?.takeIf { it.isNotBlank() }?.let { runCatching { json.readTree(it).path(key).asInt() }.getOrNull() } ?: 0
        if (limit <= 0) return null
        // Two requests at once must not both take the last place.
        em.lock(tenant, LockModeType.PESSIMISTIC_WRITE)
        val used = em.createQuery(count, Long::class.javaObjectType).setParameter("tenant", tenant).singleResult
        return if (used >= limit) "This tenant may have at most $limit $what" else null
    }
}
