package com.dataturntable.grafana

import com.dataturntable.security.EncryptionUtils
import com.dataturntable.system.SystemStateStore
import jakarta.enterprise.context.ApplicationScoped
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Proves that a query comes from the data source the platform created for a tenant in the bundled
 * Grafana. Only then is the user named by Grafana believed (INT-01).
 */
@ApplicationScoped
class GrafanaDataToken(private val state: SystemStateStore) {
    @Volatile private var secret: ByteArray? = null

    fun of(tenantId: UUID): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret(), "HmacSHA256")) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal("grafana:$tenantId".toByteArray()))
    }

    fun matches(tenantId: UUID, token: String?): Boolean = token != null && MessageDigest.isEqual(of(tenantId).toByteArray(), token.toByteArray())

    /** Created once per installation and shared by all services through the database. */
    private fun secret(): ByteArray = secret ?: run {
        state.update(KEY) { current ->
            if (current["secret"] != null) null
            else mapOf("secret" to EncryptionUtils.encrypt(Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))))
        }
        Base64.getDecoder().decode(EncryptionUtils.decrypt(state.read(KEY).getValue("secret").toString())).also { secret = it }
    }

    private companion object { const val KEY = "grafana.data-token" }
}
