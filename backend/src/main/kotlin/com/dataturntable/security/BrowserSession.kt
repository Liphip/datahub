package com.dataturntable.security

import com.dataturntable.dto.AuthResponse
import io.quarkus.vertx.http.runtime.filters.Filters
import io.vertx.core.http.HttpHeaders
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo

/**
 * The browser session (API-03, NFR-S12). The signed token lives in an HttpOnly cookie, so script
 * injected into the page cannot read it. Machine clients keep sending `Authorization: Bearer`.
 *
 * CSRF: the cookie is `SameSite=Strict`, and a request that changes state must also carry
 * [CLIENT_HEADER]. Another site cannot set a custom header without a CORS preflight, which this
 * API never answers.
 */
@ApplicationScoped
class BrowserSession {

    fun register(@Observes filters: Filters) {
        // Before authentication, which has priority 200.
        filters.register(::useCookie, 250)
    }

    private fun useCookie(context: RoutingContext) {
        val request = context.request()
        val token = request.getCookie(COOKIE)?.value
        if (token.isNullOrBlank() || request.headers().contains(HttpHeaders.AUTHORIZATION) || !usesSession(context.normalizedPath())) {
            context.next()
            return
        }
        if (request.method().name() !in SAFE_METHODS && request.getHeader(CLIENT_HEADER) != BROWSER) {
            context.response().setStatusCode(403).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .end("""{"code":"CSRF_HEADER_MISSING","message":"Requests of a browser session that change state need the header $CLIENT_HEADER: $BROWSER","error":"Missing $CLIENT_HEADER header"}""")
            return
        }
        request.headers().set(HttpHeaders.AUTHORIZATION, "Bearer $token")
        context.put(FROM_COOKIE, true)
        context.next()
    }

    companion object {
        const val COOKIE = "dt_session"
        const val CLIENT_HEADER = "X-Requested-With"
        const val BROWSER = "dataturntable"
        /** Set on the routing context of a request that was authenticated by the cookie. */
        const val FROM_COOKIE = "dataturntable.session-cookie"
        private val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")
        /** An expired session must not stand in the way of logging in again or logging out. */
        private val WITHOUT_SESSION = listOf("login", "logout", "register", "setup", "oidc/").map { "/api/internal/v1/auth/$it" }

        private fun usesSession(path: String) =
            (path.startsWith("/api/internal/v1/") || path.startsWith("/api/v1/")) && WITHOUT_SESSION.none { path.startsWith(it) }

        /**
         * Answers a login. A browser that announces itself gets the token as a cookie and never
         * sees it in the body; every other client gets it in the body and no cookie.
         */
        fun respond(status: Int, auth: AuthResponse, client: String?, uri: UriInfo, forwardedProto: String?): Response.ResponseBuilder {
            val builder = Response.status(status).header("Cache-Control", "no-store")
            val token = auth.token
            if (client != BROWSER || token == null) return builder.entity(auth)
            return builder.entity(auth.copy(token = null)).header("Set-Cookie", cookie(token, uri, forwardedProto))
        }

        /** The path covers the bundled components, for which the reverse proxy asks about the session (IAM-09). */
        fun cookie(token: String, uri: UriInfo, forwardedProto: String?, maxAge: Long = TOKEN_SECONDS): String =
            "$COOKIE=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=$maxAge" + secure(uri, forwardedProto)

        /** `; Secure` when the browser came over HTTPS, also when TLS ends at the reverse proxy. */
        fun secure(uri: UriInfo, forwardedProto: String?): String =
            if (uri.baseUri.scheme == "https" || forwardedProto?.substringBefore(',')?.trim() == "https") "; Secure" else ""

        const val TOKEN_SECONDS = 3600L
        /** A session in use is renewed once its token is this old … */
        const val RENEW_AFTER_SECONDS = 900L
        /** … until the login itself is this old. */
        const val MAX_SESSION_SECONDS = 12 * 3600L
    }
}
