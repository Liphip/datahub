package com.dataturntable.grafana

import com.dataturntable.config.RuntimeRoleConfig
import com.dataturntable.service.GrafanaProvisioningService
import com.dataturntable.service.GrafanaSyncService
import com.dataturntable.system.SystemStateStore
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.time.Instant

/** Carries organisations, users and data sources over to the bundled Grafana instances. */
@ApplicationScoped
class GrafanaSyncJob(
    private val role: RuntimeRoleConfig,
    private val config: GrafanaInstanceConfig,
    private val state: SystemStateStore,
    private val sync: GrafanaSyncService,
    private val provisioning: GrafanaProvisioningService,
) {
    private val log = Logger.getLogger(GrafanaSyncJob::class.java)

    @Scheduled(every = "15s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun run() {
        if (!role.backgroundEnabled() || !role.isControlApi() || GrafanaTargetInstance.entries.none { config.forTarget(it).isConfigured() }) return
        val now = Instant.now()
        var rebuild = false
        var since: Instant? = null
        // One replica at a time.
        val mine = state.update(KEY) { current ->
            if (current["until"]?.toString()?.let(Instant::parse)?.isAfter(now) == true) return@update null
            rebuild = current["layout"] != LAYOUT
            since = current["checked"]?.toString()?.let(Instant::parse)
            current + ("until" to now.plusSeconds(LEASE_SECONDS).toString())
        }
        if (!mine) return
        try {
            if (rebuild) sync.reconcileAll()
            since?.let { sync.queueBoundaries(it, now) }
            sync.retryFailed(now.minusSeconds(RETRY_SECONDS))
            val result = provisioning.applyPending()
            if (result.synced + result.failed > 0) log.infof("Grafana: %d change(s) carried over, %d failed", result.synced, result.failed)
            state.update(KEY) { it + mapOf("layout" to LAYOUT, "checked" to now.toString()) }
        } finally {
            state.update(KEY) { it - "until" }
        }
    }

    companion object {
        const val KEY = "grafana.sync"
        /** Raise it when what is set up in Grafana changes: everything is carried over again once. */
        private const val LAYOUT = 2
        private const val LEASE_SECONDS = 600L
        private const val RETRY_SECONDS = 300L
    }
}
