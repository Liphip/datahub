package com.dataturntable.security

import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.concurrent.ConcurrentHashMap

/**
 * Slows down password guessing: after [maxFailures] wrong passwords for an address, that address
 * is refused until the window has passed, also with the right password.
 *
 * It counts per address and not per client IP, because behind a reverse proxy all clients share
 * the proxy's IP and one attacker would lock out everybody. The price is that somebody can block
 * the password login of an account they know the address of for one window; OIDC logins are not
 * affected. Counted per control-API instance.
 */
@ApplicationScoped
class LoginThrottle {
    @ConfigProperty(name = "dataturntable.auth.max-login-failures", defaultValue = "10")
    var maxFailures: Int = 10

    @ConfigProperty(name = "dataturntable.auth.login-failure-window-seconds", defaultValue = "900")
    var windowSeconds: Long = 900

    private data class Failures(val since: Long, val count: Int)
    private val failures = ConcurrentHashMap<String, Failures>()

    /** Seconds until [email] may try again, or null if it may try now. */
    fun retryAfter(email: String, now: Long = System.currentTimeMillis()): Long? {
        if (maxFailures <= 0) return null
        val entry = failures[key(email)] ?: return null
        val left = entry.since + windowSeconds * 1000 - now
        return if (entry.count >= maxFailures && left > 0) left / 1000 + 1 else null
    }

    fun failed(email: String, now: Long = System.currentTimeMillis()) {
        // Unknown addresses are counted like known ones, so the answer does not tell them apart.
        if (failures.size >= MAX_ENTRIES) failures.values.removeIf { it.since + windowSeconds * 1000 <= now }
        if (failures.size >= MAX_ENTRIES && !failures.containsKey(key(email))) return
        failures.compute(key(email)) { _, old ->
            if (old == null || old.since + windowSeconds * 1000 <= now) Failures(now, 1) else old.copy(count = old.count + 1)
        }
    }

    fun succeeded(email: String) {
        failures.remove(key(email))
    }

    private fun key(email: String) = email.trim().lowercase().take(320)

    private companion object { const val MAX_ENTRIES = 50_000 }
}
