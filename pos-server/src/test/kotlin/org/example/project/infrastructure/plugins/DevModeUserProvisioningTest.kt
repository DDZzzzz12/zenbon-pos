package org.example.project.infrastructure.plugins

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.example.project.core.security.JwtConfig
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.verifyPassword
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A dev-mode request with no JWT is attributed to `dev-user`, created on first use as an ADMIN in the
 * ADMIN permission group, through the employee repository — and never with an empty password hash.
 */
@Tag("testdb")
@DisplayName("Dev-mode user provisioning")
class DevModeUserProvisioningTest {
    /** Outside `/api`, so RouteAuthorizationPlugin does not look at it; only `getTokenClaims` runs. */
    private val probe: Route.() -> Unit = {
        get("/__probe/dev-claims") {
            val claims = call.getTokenClaims()
            call.respondText("${claims?.employeeId}|${claims?.employeeNumber}|${claims?.role}")
        }
    }

    @Test
    fun `the first request creates dev-user as a grouped ADMIN with a real password hash, the second reuses it`() =
        testDbApp(extraRoutes = probe) { client, db ->
            val before = JwtConfig.isDevelopmentMode
            JwtConfig.setDevelopmentMode(true)
            val (first, second) =
                try {
                    val response = client.get("/__probe/dev-claims")
                    assertEquals(HttpStatusCode.OK, response.status)
                    response.bodyAsText() to client.get("/__probe/dev-claims").bodyAsText()
                } finally {
                    JwtConfig.setDevelopmentMode(before)
                }

            val (employeeId, employeeNumber, role) = first.split("|")
            assertEquals("DEV-001", employeeNumber)
            assertEquals("ADMIN", role)
            assertEquals(first, second, "the second request reuses the dev user instead of creating another")

            val repository = db.seed.repository<EmployeeRepository>()
            val stored = assertNotNull(db.engine.transactor.run { repository.getEmployeeByUsername("dev-user") })
            assertEquals(employeeId, stored.id.toString())
            assertEquals("0000", stored.pin)
            assertEquals("ADMIN", db.engine.transactor.run { repository.getPermissionGroupCode(stored.id) })
            assertTrue(stored.passwordHash.startsWith("\$2"), "the dev user's password hash is a bcrypt hash, not empty")
            assertFalse(verifyPassword("", stored.passwordHash), "the empty password does not log the dev user in")
        }
}
