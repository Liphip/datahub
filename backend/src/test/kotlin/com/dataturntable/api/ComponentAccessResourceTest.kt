package com.dataturntable.api

import com.dataturntable.test.TestAuthHelpers
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import org.hamcrest.CoreMatchers.notNullValue
import org.junit.jupiter.api.Test

@QuarkusTest
class ComponentAccessResourceTest {
    private val base = "/api/internal/v1/components"

    @Test
    fun `the session decides about the bundled components`() {
        val token = TestAuthHelpers.createAdminToken()
        for (component in listOf("dashboard", "monitoring")) {
            given().get("$base/$component/access").then().statusCode(401)
            given().cookie("dt_session", token).get("$base/$component/access").then().statusCode(204).header(ComponentAccessResource.USER, notNullValue())
        }
        given().cookie("dt_session", token).get("$base/other/access").then().statusCode(403)
        given().cookie("dt_session", "forged").get("$base/dashboard/access").then().statusCode(401)
    }
}
