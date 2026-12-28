package com.dataturntable.api

import com.dataturntable.test.TestAuthHelpers
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.smallrye.jwt.build.Jwt
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.notNullValue
import org.hamcrest.CoreMatchers.nullValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/** API-03, NFR-S12: the browser's token is out of reach of scripts and useless to other sites. */
@QuarkusTest
class BrowserSessionTest {
    private val auth = "/api/internal/v1/auth"

    private fun login(browser: Boolean = true, proto: String? = null): Response {
        TestAuthHelpers.createAdminToken()
        val request = given().contentType(ContentType.JSON).body(mapOf("email" to "admin@example.com", "password" to "AdminPass!123"))
        if (browser) request.header("X-Requested-With", "dataturntable")
        proto?.let { request.header("X-Forwarded-Proto", it) }
        return request.post("$auth/login").then().statusCode(200).extract().response()
    }

    private fun claims(token: String): Map<String, Any> =
        io.restassured.path.json.JsonPath(String(java.util.Base64.getUrlDecoder().decode(token.split('.')[1]))).getMap("")

    @Test
    fun `a browser gets the token only as an HttpOnly cookie`() {
        val response = login()
        assertNull(response.jsonPath().getString("token"))
        assertEquals("admin@example.com", response.jsonPath().getString("user.email"))
        val header = response.header("Set-Cookie")
        listOf("dt_session=", "HttpOnly", "SameSite=Strict", "Path=/api").forEach { assertTrue(it in header, "$it missing in $header") }
        assertFalse("Secure" in header)
        assertTrue("; Secure" in login(proto = "https").header("Set-Cookie"))

        given().cookie("dt_session", response.cookie("dt_session")).get("$auth/me").then().statusCode(200).body("email", equalTo("admin@example.com"))
    }

    @Test
    fun `other clients get the token in the body and no cookie`() {
        val response = login(browser = false)
        assertNull(response.cookie("dt_session"))
        given().header("Authorization", "Bearer ${response.jsonPath().getString("token")}").get("$auth/me").then().statusCode(200)
    }

    @Test
    fun `changing state with the cookie needs the custom header`() {
        val cookie = login().cookie("dt_session")
        val root = given().cookie("dt_session", cookie).get("/api/internal/v1/tenants").then().statusCode(200).extract().jsonPath().getString("[0].id")
        fun switch() = given().cookie("dt_session", cookie).contentType(ContentType.JSON).body(mapOf("tenantId" to root))
        switch().post("$auth/switch-tenant").then().statusCode(403).body("code", equalTo("CSRF_HEADER_MISSING"))
        switch().header("X-Requested-With", "XMLHttpRequest").post("$auth/switch-tenant").then().statusCode(403)
        switch().header("X-Requested-With", "dataturntable").post("$auth/switch-tenant")
            .then().statusCode(200).body("token", nullValue()).cookie("dt_session", notNullValue())
    }

    @Test
    fun `password guessing is slowed down per account`() {
        val email = "guessed-${java.util.UUID.randomUUID()}@example.test"
        fun attempt() = given().contentType(ContentType.JSON).body(mapOf("email" to email, "password" to "wrong")).post("$auth/login").then()
        repeat(10) { attempt().statusCode(401) }
        attempt().statusCode(429).header("Retry-After", notNullValue())
        login()
    }

    @Test
    fun `an expired session blocks neither a new login nor the logout`() {
        given().cookie("dt_session", "not-a-token").get("$auth/me").then().statusCode(401)
        given().cookie("dt_session", "not-a-token").contentType(ContentType.JSON).header("X-Requested-With", "dataturntable")
            .body(mapOf("email" to "admin@example.com", "password" to "wrong")).post("$auth/login").then().statusCode(401).body("error", equalTo("Invalid credentials"))
        val header = given().cookie("dt_session", "not-a-token").post("$auth/logout").then().statusCode(204).extract().header("Set-Cookie")
        assertTrue("Max-Age=0" in header)
    }

    @Test
    fun `a session in use is renewed until the login is twelve hours old`() {
        val fresh = login().cookie("dt_session")
        val original = claims(fresh)
        assertNull(given().cookie("dt_session", fresh).get("$auth/me").then().statusCode(200).extract().cookie("dt_session"))

        fun aged(issuedAgo: Long, startedAgo: Long): String {
            val now = Instant.now().epochSecond
            return Jwt.issuer("https://dataturntable.io").subject(original["sub"].toString()).upn("admin@example.com")
                .claim("authorizationVersion", original["authorizationVersion"]).claim("tenantId", original["tenantId"])
                .claim("sessionStart", now - startedAgo).issuedAt(now - issuedAgo).expiresAt(now + 600).sign()
        }
        val renewed = given().cookie("dt_session", aged(1200, 7200)).get("$auth/me").then().statusCode(200).extract().cookie("dt_session")
        assertEquals(original["tenantId"], claims(renewed)["tenantId"])
        assertTrue((Instant.now().epochSecond - claims(renewed)["sessionStart"].toString().toLong()) in 7195..7300)
        given().cookie("dt_session", renewed).get("$auth/me").then().statusCode(200)

        assertNull(given().cookie("dt_session", aged(1200, 13 * 3600)).get("$auth/me").then().statusCode(200).extract().cookie("dt_session"))
        // Bearer clients renew nothing.
        assertNull(given().header("Authorization", "Bearer ${aged(1200, 7200)}").get("$auth/me").then().statusCode(200).extract().cookie("dt_session"))
    }
}
