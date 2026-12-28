package com.dataturntable.engine

import com.dataturntable.system.KubernetesApi
import org.jboss.logging.Logger
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The main process of a running pod, attached over the Kubernetes API, as a [Process]: the module
 * runtime talks to a pod exactly as it talks to `docker run -i`. The pod is deleted when the
 * process has ended or is destroyed.
 */
internal class KubernetesPodProcess(private val podPath: String) : Process(), WebSocket.Listener {
    private val log = Logger.getLogger(KubernetesPodProcess::class.java)
    private val stdout = Stream()
    private val stderr = Stream()
    private val ended = CountDownLatch(1)
    private val ending = AtomicBoolean()
    @Volatile private var exit = UNKNOWN_EXIT
    /** Channel of the message being received; -1 between messages. */
    private var channel = -1

    private val socket: WebSocket =
        KubernetesApi.webSocket("$podPath/attach?stdin=true&stdout=true&stderr=true&container=module", "v4.channel.k8s.io", this)

    private val stdin = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        @Synchronized
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var at = offset
            while (at < offset + length) {
                val size = minOf(CHUNK, offset + length - at)
                val message = ByteBuffer.allocate(size + 1).put(STDIN).put(bytes, at, size).flip()
                try {
                    socket.sendBinary(message, true).get(60, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    throw IOException("The connection to the module pod is closed", e)
                }
                at += size
            }
        }
    }

    // ── Messages: one byte with the channel, then the data ───────────────────

    override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
        if (channel < 0 && data.hasRemaining()) channel = data.get().toInt()
        val bytes = ByteArray(data.remaining()).also { data.get(it) }
        when (channel) { 1 -> stdout.put(bytes); 2 -> stderr.put(bytes) }
        if (last) channel = -1
        webSocket.request(1)
        return null
    }

    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
        end()
        return null
    }

    override fun onError(webSocket: WebSocket, error: Throwable) {
        log.debugf("Connection to %s failed: %s", podPath, error.message)
        end()
    }

    /** The connection does not carry the exit code; the pod's status has it a moment later. */
    private fun end() {
        if (!ending.compareAndSet(false, true)) return
        Thread.ofVirtual().start {
            try {
                exit = readExitCode()
            } finally {
                remove()
                ended.countDown()
                // Last, so that whoever read to the end finds the exit code.
                stdout.finish(); stderr.finish()
            }
        }
    }

    private fun readExitCode(): Int {
        repeat(50) {
            val state = runCatching { KubernetesApi.request("GET", podPath) ?: return UNKNOWN_EXIT }.getOrNull()
                ?.at("/status/containerStatuses/0/state/terminated")
            if (state != null && state.has("exitCode")) {
                return state.path("exitCode").asInt()
            }
            Thread.sleep(200)
        }
        return UNKNOWN_EXIT
    }

    private fun remove() {
        runCatching { KubernetesApi.request("DELETE", "$podPath?gracePeriodSeconds=0") }
            .onFailure { log.warnf("Could not delete %s: %s", podPath, it.message) }
    }

    // ── Process ──────────────────────────────────────────────────────────────

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = stderr
    override fun waitFor(): Int { ended.await(); return exit }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = ended.await(timeout, unit)
    override fun isAlive(): Boolean = ended.count > 0 && !ending.get()
    override fun exitValue(): Int = if (ended.count > 0) throw IllegalThreadStateException("The module pod is still running") else exit
    override fun destroyForcibly(): Process = apply { destroy() }

    override fun destroy() {
        if (!ending.compareAndSet(false, true)) return
        socket.abort()
        ended.countDown()
        stdout.finish(); stderr.finish()
        // Callers hold no lock for long: a warm container is destroyed while the pool is tidied up.
        Thread.ofVirtual().start { remove() }
    }

    /** Output as it arrives. A full buffer holds back the connection and with it the module. */
    private class Stream : InputStream() {
        private val chunks = ArrayBlockingQueue<ByteArray>(256)
        @Volatile private var finished = false
        private var current = ByteBuffer.allocate(0)

        fun put(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            while (!finished && !chunks.offer(bytes, 1, TimeUnit.SECONDS)) Unit
        }

        fun finish() { finished = true }

        private fun fill(): Boolean {
            while (!current.hasRemaining()) {
                val done = finished
                val next = chunks.poll(if (done) 0 else 200, TimeUnit.MILLISECONDS)
                if (next != null) current = ByteBuffer.wrap(next) else if (done) return false
            }
            return true
        }

        override fun read(): Int = if (fill()) current.get().toInt() and 0xff else -1

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!fill()) return -1
            return minOf(length, current.remaining()).also { current.get(target, offset, it) }
        }
    }

    private companion object {
        const val STDIN: Byte = 0
        const val CHUNK = 32 * 1024
        const val UNKNOWN_EXIT = 255
    }
}
