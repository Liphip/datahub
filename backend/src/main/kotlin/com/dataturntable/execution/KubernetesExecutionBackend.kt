package com.dataturntable.execution

import com.dataturntable.engine.KubernetesModulePods
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.util.UUID

/** Same execution as [DockerExecutionBackend], where modules run as pods. */
@ApplicationScoped
class KubernetesExecutionBackend : ExecutionBackend {
    override val name = "kubernetes"
    @Inject lateinit var docker: DockerExecutionBackend
    @Inject lateinit var pods: KubernetesModulePods

    override fun submit(request: ExecutionRequest): ExecutionResult = docker.submit(request)

    override fun cancel(executionId: UUID): Boolean = runCatching { pods.remove("dt-execution-$executionId") }.getOrDefault(false)
}
