package com.dataturntable.api

import com.dataturntable.auth.OidcLoginService
import com.dataturntable.security.BrowserSession
import io.quarkus.oidc.IdToken
import io.quarkus.security.Authenticated
import jakarta.inject.Inject
import jakarta.ws.rs.*
import jakarta.ws.rs.core.*
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.net.URI

@Path("/api/internal/v1/auth/oidc")
class OidcResource {
    @Inject lateinit var logins: OidcLoginService
    @Inject @IdToken lateinit var idToken: JsonWebToken
    @ConfigProperty(name = "dataturntable.oidc.enabled", defaultValue = "false") var enabled: Boolean = false

    @GET @Path("/status") @Produces(MediaType.APPLICATION_JSON)
    fun status(): Response = Response.ok(mapOf("enabled" to enabled)).header("Cache-Control", "no-store").build()

    @GET @Path("/login") @Authenticated
    fun login(@Context uri: UriInfo, @HeaderParam("X-Forwarded-Proto") proto: String?): Response {
        if (!enabled) return Response.status(404).build()
        return try {
            val issuer = idToken.issuer ?: return Response.status(401).build()
            val subject = idToken.subject ?: return Response.status(401).build()
            val handoff = logins.begin(issuer, subject)
            Response.seeOther(URI.create("/login?oidcCode=${handoff.code}"))
                .header("Set-Cookie", browserCookie(handoff.browser, uri, 60, proto))
                .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer").build()
        } catch (_: SecurityException) {
            // The browser navigated here itself, so the answer has to be a page a person can read.
            Response.seeOther(URI.create("/login?oidcError=not_linked")).header("Cache-Control", "no-store").build()
        }
    }

    @POST @Path("/exchange") @Consumes(MediaType.APPLICATION_JSON) @Produces(MediaType.APPLICATION_JSON)
    fun exchange(
        request: Map<String, String>, @CookieParam("dt_oidc_handoff") browser: String?, @Context uri: UriInfo,
        @HeaderParam(BrowserSession.CLIENT_HEADER) client: String?, @HeaderParam("X-Forwarded-Proto") proto: String?,
    ): Response {
        if (!enabled) return Response.status(404).build()
        return try {
            BrowserSession.respond(200, logins.exchange(request["code"] ?: "", browser ?: ""), client, uri, proto)
                .header("Set-Cookie", browserCookie("", uri, 0, proto)).build()
        } catch (_: SecurityException) {
            Response.status(401).entity(mapOf("error" to "Invalid or expired login handoff"))
                .header("Cache-Control", "no-store").build()
        }
    }

    private fun browserCookie(value: String, uri: UriInfo, age: Int, proto: String?): String =
        "dt_oidc_handoff=$value; Path=/api/internal/v1/auth/oidc; HttpOnly; SameSite=Strict; Max-Age=$age" +
            BrowserSession.secure(uri, proto)
}
