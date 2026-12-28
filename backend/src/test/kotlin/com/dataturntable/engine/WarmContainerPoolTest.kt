package com.dataturntable.engine

import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.PrintWriter
import java.util.UUID

/** Who gets a used container, without Docker: a `cat` process stands in for it. */
@QuarkusTest
class WarmContainerPoolTest {
    @Inject lateinit var metrics: PipelineMetrics

    private fun pool() = WarmContainerPool().apply { pipelineMetrics = metrics; basePoolSize = 0; moduleCacheMax = 1; usedMax = 2 }

    private fun container(tenant: UUID?, requirements: String = ""): WarmContainer {
        val process = ProcessBuilder("cat").start()
        return WarmContainer("test", process, PrintWriter(process.outputStream, true), process.inputStream.bufferedReader(), requirements).also { it.tenantId = tenant }
    }

    @Test
    fun `a used container only serves the tenant it ran for`() {
        val pool = pool(); val a = UUID.randomUUID(); val b = UUID.randomUUID()
        val used = container(a)
        pool.release(used, true)
        assertNull(pool.acquire("", b))
        assertNull(pool.acquire("numpy", a))
        assertNull(pool.acquire("", null))
        assertSame(used, pool.acquire("", a))
        used.destroy()
    }

    @Test
    fun `surplus, failed and unassigned containers are discarded`() {
        val pool = pool(); val tenants = List(3) { UUID.randomUUID() }
        fun gone(c: WarmContainer) { c.process.waitFor(); assertFalse(c.alive) }
        val first = container(tenants[0]); val second = container(tenants[0])
        pool.release(first, true); pool.release(second, true)
        gone(first)
        val others = tenants.drop(1).map { container(it).also { c -> pool.release(c, true) } }
        gone(second) // the oldest of three when two may be kept
        assertTrue(others.all { it.alive })
        container(null).let { pool.release(it, true); gone(it) }
        container(tenants[0]).let { pool.release(it, false); gone(it) }
        others.forEach { it.destroy() }
    }
}
