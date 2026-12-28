package com.dataturntable.grafana

import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional

@ApplicationScoped
/**
 * Defines the class `GrafanaInstanceConfig`, the contract implemented by this source unit.
 */
class GrafanaInstanceConfig(
    @ConfigProperty(name = "dataturntable.grafana.dashboard.enabled", defaultValue = "false")
    private val dashboardEnabled: Boolean,
    @ConfigProperty(name = "dataturntable.grafana.dashboard.base-url", defaultValue = "")
    private val dashboardBaseUrl: String,
    @ConfigProperty(name = "dataturntable.grafana.dashboard.admin-user", defaultValue = "")
    private val dashboardAdminUser: Optional<String>,
    @ConfigProperty(name = "dataturntable.grafana.dashboard.admin-password", defaultValue = "")
    private val dashboardAdminPassword: Optional<String>,
    @ConfigProperty(name = "dataturntable.grafana.dashboard.data-url", defaultValue = "http://public-api:8080")
    private val dashboardDataUrl: String,
    @ConfigProperty(name = "dataturntable.grafana.monitoring.enabled", defaultValue = "false")
    private val monitoringEnabled: Boolean,
    @ConfigProperty(name = "dataturntable.grafana.monitoring.base-url", defaultValue = "")
    private val monitoringBaseUrl: String,
    @ConfigProperty(name = "dataturntable.grafana.monitoring.admin-user", defaultValue = "")
    private val monitoringAdminUser: Optional<String>,
    @ConfigProperty(name = "dataturntable.grafana.monitoring.admin-password", defaultValue = "")
    private val monitoringAdminPassword: Optional<String>,
) {

    /**
     * Defines the class `Target`, the contract implemented by this source unit.
     */
    data class Target(
        val enabled: Boolean,
        val baseUrl: String,
        val adminUser: String,
        val adminPassword: String,
        /** Where this Grafana reaches the service that answers queries (INT-01). */
        val dataUrl: String? = null,
    ) {
        /**
         * Evaluates the named capability or state predicate.
         */
        fun isConfigured(): Boolean =
            enabled && baseUrl.isNotBlank() && adminUser.isNotBlank() && adminPassword.isNotBlank()
    }

    /**
     * Implements `forTarget` for this source unit.
     */
    fun forTarget(target: GrafanaTargetInstance): Target =
        when (target) {
            GrafanaTargetInstance.DASHBOARD -> Target(
                dashboardEnabled,
                dashboardBaseUrl.trimEnd('/'),
                dashboardAdminUser.orElse(""),
                dashboardAdminPassword.orElse(""),
                dashboardDataUrl.trimEnd('/')
            )
            GrafanaTargetInstance.MONITORING -> Target(
                monitoringEnabled,
                monitoringBaseUrl.trimEnd('/'),
                monitoringAdminUser.orElse(""),
                monitoringAdminPassword.orElse(""),
                null
            )
        }
}
