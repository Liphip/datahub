package com.dataturntable.system

import com.dataturntable.json.JsonObjectMappers
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** The API of the cluster this process runs in, with the rights of the pod's service account. */
object KubernetesApi {
    class ApiException(val status: Int, message: String) : IOException(message)

    private const val SERVER = "kubernetes.default.svc"
    private val account: Path = Path.of("/var/run/secrets/kubernetes.io/serviceaccount")
    private val json = JsonObjectMappers.create()

    val available: Boolean get() = System.getenv("KUBERNETES_SERVICE_HOST") != null

    val namespace: String by lazy { Files.readString(account.resolve("namespace")).trim() }

    private val client: HttpClient by lazy {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            Files.newInputStream(account.resolve("ca.crt")).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
                .forEachIndexed { i, certificate -> setCertificateEntry("ca$i", certificate) }
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .sslContext(SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }).build()
    }

    // Read for every request, because the cluster replaces it about once an hour.
    private fun authorization() = "Bearer " + Files.readString(account.resolve("token")).trim()

    /** Answers with the JSON at [path]; null if there is none (404). */
    fun request(method: String, path: String, body: Any? = null): JsonNode? {
        val request = HttpRequest.newBuilder(URI.create("https://$SERVER$path")).timeout(Duration.ofSeconds(15))
            .header("Authorization", authorization()).header("Content-Type", "application/json")
            .method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() == 404) return null
        if (response.statusCode() !in 200..299) {
            val reason = runCatching { json.readTree(response.body()).path("message").asText("") }.getOrDefault("")
            throw ApiException(response.statusCode(), "Kubernetes answered ${response.statusCode()} for $method $path: $reason")
        }
        return json.readTree(response.body())
    }

    fun webSocket(path: String, protocol: String, listener: WebSocket.Listener): WebSocket =
        client.newWebSocketBuilder().header("Authorization", authorization()).subprotocols(protocol)
            .connectTimeout(Duration.ofSeconds(10)).buildAsync(URI.create("wss://$SERVER$path"), listener).get(20, TimeUnit.SECONDS)
}
