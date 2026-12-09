package org.example.project.features.employee

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.features.employee.data.service.GroupCapabilityResolver
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A role change takes effect on the very next capability check. `updateEmployee` evicts the
 * [GroupCapabilityResolver] cache entry only after its transaction commits: evicting inside it let a
 * concurrent check re-cache the old group from the not-yet-committed state. On TestDb.
 */
@Tag("testdb")
@DisplayName("Role change refreshes the capability cache")
class RoleChangeCapabilityRefreshTest {
    @Test
    fun `promoting a cashier to manager grants the manager capabilities right after the response`() {
        lateinit var cashier: UUID
        testDbApp(setupData = { db ->
            db.seed.admin()
            cashier = db.seed.cashier().id
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val resolver = GlobalContext.get().get<GroupCapabilityResolver>()

            // Primed: the cashier's group is now cached.
            assertFalse(Capability.EMPLOYEE_WRITE in resolver.forEmployee(cashier))

            val response =
                client.put("/api/employees/$cashier") {
                    bearerAuth(token)
                    setBody(TextContent("""{"role":"MANAGER"}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            assertTrue(Capability.EMPLOYEE_WRITE in resolver.forEmployee(cashier), "MANAGER's EMPLOYEE_WRITE after the role change")
            assertEquals("MANAGER", resolver.groupCodeFor(cashier))
        }
    }
}
