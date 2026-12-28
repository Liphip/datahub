package com.dataturntable.security

import com.dataturntable.auth.ApiKey
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.security.AuthenticationFailedException
import io.quarkus.security.identity.AuthenticationRequestContext
import io.quarkus.security.identity.IdentityProvider
import io.quarkus.security.identity.IdentityProviderManager
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.identity.request.AuthenticationRequest
import io.quarkus.security.identity.request.BaseAuthenticationRequest
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.vertx.http.runtime.security.ChallengeData
import io.quarkus.vertx.http.runtime.security.HttpAuthenticationMechanism
import io.quarkus.vertx.http.runtime.security.HttpCredentialTransport
import io.smallrye.jwt.auth.principal.DefaultJWTCallerPrincipal
import io.smallrye.mutiny.Uni
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import org.jose4j.jwt.JwtClaims
import java.time.Instant

class ManagementKeyRequest(val rawKey: String) : BaseAuthenticationRequest()

/**
 * Management API keys (API-04, API-05): `X-API-Key: dtm_…` on the management and data APIs.
 *
 * A key acts as its own service account, whose only membership holds the key's scopes in the
 * key's tenant. So every permission check and the audit trail treat it like any other user.
 */
@ApplicationScoped
class ManagementKeyMechanism : HttpAuthenticationMechanism {
    override fun authenticate(context: RoutingContext, manager: IdentityProviderManager): Uni<SecurityIdentity> {
        val key = context.request().getHeader(HEADER)
        val path = context.normalizedPath()
        // The ingest API reads the same header itself, for its own kind of key.
        if (key == null || !key.startsWith(PREFIX) || path.startsWith("/api/ingest/") ||
            context.request().headers().contains("Authorization")) return Uni.createFrom().nullItem()
        return manager.authenticate(ManagementKeyRequest(key))
    }

    override fun getChallenge(context: RoutingContext): Uni<ChallengeData> = Uni.createFrom().nullItem()
    override fun getCredentialTypes(): Set<Class<out AuthenticationRequest>> = setOf(ManagementKeyRequest::class.java)
    override fun getCredentialTransport(context: RoutingContext): Uni<HttpCredentialTransport> =
        Uni.createFrom().item(HttpCredentialTransport(HttpCredentialTransport.Type.OTHER_HEADER, HEADER))
    override fun getPriority(): Int = HttpAuthenticationMechanism.DEFAULT_PRIORITY + 1000

    companion object {
        const val HEADER = "X-API-Key"
        const val PREFIX = "dtm_"
    }
}

@ApplicationScoped
class ManagementKeyIdentityProvider : IdentityProvider<ManagementKeyRequest> {
    @Inject lateinit var em: EntityManager

    override fun getRequestType(): Class<ManagementKeyRequest> = ManagementKeyRequest::class.java

    override fun authenticate(request: ManagementKeyRequest, context: AuthenticationRequestContext): Uni<SecurityIdentity> =
        context.runBlocking { QuarkusTransaction.requiringNew().call { identify(request.rawKey) } }

    private fun identify(rawKey: String): SecurityIdentity {
        val now = Instant.now()
        val key = em.createQuery(
            "SELECT k FROM ApiKey k JOIN FETCH k.serviceAccount JOIN FETCH k.tenant WHERE k.keyHash = :hash AND k.kind = :kind AND k.isActive = true",
            ApiKey::class.java,
        ).setParameter("hash", IngestAuthorizationService.sha256(rawKey)).setParameter("kind", ApiKey.Kind.MANAGEMENT)
            .resultList.singleOrNull()
        val account = key?.serviceAccount
        if (key == null || account == null || !account.isActive || key.expiresAt?.isAfter(now) == false) {
            throw AuthenticationFailedException("Invalid API key")
        }
        // Once a minute is precise enough to find unused keys and keeps reads from writing.
        if (key.lastUsedAt?.isAfter(now.minusSeconds(60)) != true) key.lastUsedAt = now
        val claims = JwtClaims().apply {
            subject = account.id.toString()
            setClaim("upn", account.email)
            setClaim("tenantId", key.tenant?.id.toString())
            setClaim("authorizationVersion", account.authorizationVersion)
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(DefaultJWTCallerPrincipal(claims)).build()
    }
}
