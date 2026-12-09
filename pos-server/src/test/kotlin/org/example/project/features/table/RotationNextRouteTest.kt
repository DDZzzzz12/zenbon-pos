package org.example.project.features.table

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.rotation.RotationDto
import org.example.project.features.employee.data.service.GroupCapabilityResolver
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class RotationNextRouteTest {
    private fun TestSeed.seedPoolEmployee(number: String) {
        val emp = cashier(employeeNumber = number, username = "u_$number")
        write { repository<EmployeeRepository>().setRotationPool(emp.id, true) }
    }

    @Test
    fun returnsNextAndVersion() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.seed.seedPoolEmployee("001")
                db.seed.seedPoolEmployee("002")
                db.seed.setRoundRobinAssignment(true)
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/tables/rotation/next") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = testJson.decodeFromString<RotationDto.NextSnapshotDto>(response.bodyAsText())
            assertEquals("001", body.next?.employeeNumber)
        }

    @Test
    fun returnsNullNextWhenToggleOff() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.seed.seedPoolEmployee("001")
                db.seed.setRoundRobinAssignment(false)
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/tables/rotation/next") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = testJson.decodeFromString<RotationDto.NextSnapshotDto>(response.bodyAsText())
            assertNull(body.next)
        }

    @Test
    fun unauthenticatedIs401() =
        testDbApp { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tables/rotation/next").status)
        }

    @Test
    fun employeeWithoutTableReadIs403() {
        lateinit var cashier: UUID
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                cashier = db.seed.cashier().id
            },
        ) { client, db ->
            // Sign-in is refused for a user without a permission group, so the group is taken away
            // after the login: the token outlives it and the route must still say 403. No repository
            // un-assigns a group (an employee always has one), so the row builder deletes it.
            val token = TestAuthHelper.loginAsCashier(client)
            db.seed.rows.delete("employee_permission_group", mapOf("employee_id" to cashier))
            // The login cached the capabilities; a raw delete does not evict them, the service paths do.
            GlobalContext.get().get<GroupCapabilityResolver>().invalidate(cashier)
            val response = client.get("/api/tables/rotation/next") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        }
    }
}
