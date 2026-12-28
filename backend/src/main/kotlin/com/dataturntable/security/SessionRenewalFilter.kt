package com.dataturntable.security

import com.dataturntable.service.AuthService
import io.quarkus.security.identity.SecurityIdentity
import io.vertx.ext.web.RoutingContext
import jakarta.annotation.Priority
import jakarta.inject.Inject
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerResponseContext
import jakarta.ws.rs.container.ContainerResponseFilter
import jakarta.ws.rs.ext.Provider
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant

/**
 * Keeps a browser session alive while it is used: tokens stay short-lived (IAM-14), but nobody is
 * thrown out in the middle of editing. The renewed token carries the same user, tenant and
 * authorization version, so a revoked session is not brought back.
 */
@Provider
@Priority(Priorities.USER)
class SessionRenewalFilter : ContainerResponseFilter {
    @Inject lateinit var identity: SecurityIdentity
    @Inject lateinit var routing: RoutingContext
    @Inject lateinit var auth: AuthService

    override fun filter(request: ContainerRequestContext, response: ContainerResponseContext) {
        if (response.status >= 400 || routing.get<Boolean>(BrowserSession.FROM_COOKIE) != true) return
        if (response.headers.containsKey("Set-Cookie")) return
        val token = identity.principal as? JsonWebToken ?: return
        val now = Instant.now().epochSecond
        if (now - token.issuedAtTime < BrowserSession.RENEW_AFTER_SECONDS) return
        val started = AuthService.sessionStart(token)
        if (now - started > BrowserSession.MAX_SESSION_SECONDS) return
        response.headers.add("Set-Cookie", BrowserSession.cookie(auth.renew(token), request.uriInfo, request.getHeaderString("X-Forwarded-Proto")))
    }
}
