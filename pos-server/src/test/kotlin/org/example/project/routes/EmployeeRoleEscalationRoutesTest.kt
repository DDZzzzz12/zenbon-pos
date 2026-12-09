package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.employeeOrNull
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The role matrix for creating employees and changing their role (QA admin19 NOTE-i).
 *
 * A role moves the employee into the role's permission group, so the role field must obey the group
 * endpoint's rule: nobody confers capabilities they do not hold. A manager may create and move
 * cashiers and managers; only an administrator may create, promote to or demote from ADMIN.
 */
@DisplayName("Employee role escalation")
@Tag("testdb")
class EmployeeRoleEscalationRoutesTest {
    private fun idOf(
        db: TestDbScope,
        username: String,
    ) = db.seed.employeeByUsername(username).id

    private fun roleOf(
        db: TestDbScope,
        username: String,
    ) = db.seed.employeeByUsername(username).role

    private suspend fun HttpClient.create(
        token: String,
        username: String,
        role: String,
    ): HttpResponse =
        post("/api/employees") {
            bearerAuth(token)
            setBody(
                TextContent(
                    """{"username":"$username","password":"secret123","role":"$role"}""",
                    ContentType.Application.Json,
                ),
            )
        }

    private suspend fun HttpClient.changeRole(
        db: TestDbScope,
        token: String,
        username: String,
        role: String,
    ): HttpResponse =
        put("/api/employees/${idOf(db, username)}") {
            bearerAuth(token)
            setBody(TextContent("""{"role":"$role"}""", ContentType.Application.Json))
        }

    private suspend fun assertStatus(
        expected: HttpStatusCode,
        response: HttpResponse,
    ) = assertEquals(expected, response.status, response.bodyAsText())

    @Test
    fun `a manager cannot create an administrator`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.manager()
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            assertStatus(HttpStatusCode.Forbidden, client.create(token, "sneaky", "ADMIN"))
            assertNull(db.seed.employeeOrNull("sneaky"))
        }

    @Test
    fun `a manager can create cashiers and managers`() =
        testDbApp(setupData = { db -> db.seed.manager() }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            assertStatus(HttpStatusCode.Created, client.create(token, "newcashier", "CASHIER"))
            assertStatus(HttpStatusCode.Created, client.create(token, "newmanager", "MANAGER"))
        }

    @Test
    fun `an administrator can create an administrator`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertStatus(HttpStatusCode.Created, client.create(token, "secondadmin", "ADMIN"))
        }

    @Test
    fun `a manager cannot promote a cashier to administrator`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.manager()
            db.seed.cashier()
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            assertStatus(HttpStatusCode.Forbidden, client.changeRole(db, token, "cashier", "ADMIN"))
            assertEquals(EmployeeRole.CASHIER, roleOf(db, "cashier"))
        }

    @Test
    fun `a manager can promote a cashier to manager`() =
        testDbApp(setupData = { db ->
            db.seed.manager()
            db.seed.cashier()
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            assertStatus(HttpStatusCode.OK, client.changeRole(db, token, "cashier", "MANAGER"))
            assertEquals(EmployeeRole.MANAGER, roleOf(db, "cashier"))
        }

    @Test
    fun `a manager cannot demote an administrator even when another admin exists`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.admin(employeeNumber = "ADM002", username = "admin2")
            db.seed.manager()
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            assertStatus(HttpStatusCode.Forbidden, client.changeRole(db, token, "admin2", "CASHIER"))
            assertEquals(EmployeeRole.ADMIN, roleOf(db, "admin2"))
        }

    @Test
    fun `an administrator can promote a manager to administrator`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.manager()
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertStatus(HttpStatusCode.OK, client.changeRole(db, token, "manager", "ADMIN"))
            assertEquals(EmployeeRole.ADMIN, roleOf(db, "manager"))
        }
}
