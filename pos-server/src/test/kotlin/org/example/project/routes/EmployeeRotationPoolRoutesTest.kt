package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.http.content.*
import org.example.project.core.error.ProblemDetail
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.employeeById
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@DisplayName("Employee Rotation Pool Routes")
@Tag("testdb")
class EmployeeRotationPoolRoutesTest {
    @Nested
    @DisplayName("PATCH /api/employees/{id}/rotation-pool")
    inner class PatchRotationPool {
        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response =
                    client.patch("/api/employees/00000000-0000-0000-0000-000000000001/rotation-pool") {
                        setBody(TextContent("""{"inRotationPool":true}""", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `manager can toggle rotation pool`() =
            testDbApp(
                setupData = { db -> db.seed.manager() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                // Bootstrap always seeds the shared terminal-device account (BootSeeds.bootstrapInitialData),
                // so `Employee.all().first()` is not reliably the manager created above; target it by username.
                val targetId = db.seed.employeeByUsername("manager").id
                val response =
                    client.patch("/api/employees/$targetId/rotation-pool") {
                        bearerAuth(token)
                        setBody(TextContent("""{"inRotationPool":true}""", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            }

        @Test
        fun `cashier is forbidden from changing rotation pool`() =
            testDbApp(
                setupData = { db -> db.seed.cashier() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsCashier(client)
                val targetId = db.seed.employeeByUsername("cashier").id
                val response =
                    client.patch("/api/employees/$targetId/rotation-pool") {
                        bearerAuth(token)
                        setBody(TextContent("""{"inRotationPool":true}""", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Forbidden, response.status)
            }

        @Test
        fun `returns 400 for invalid employee ID`() =
            testDbApp(
                setupData = { db -> db.seed.manager() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                val response =
                    client.patch("/api/employees/invalid-uuid/rotation-pool") {
                        bearerAuth(token)
                        setBody(TextContent("""{"inRotationPool":true}""", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `a terminal account cannot join the rotation pool`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    db.seed.terminalDeviceEmployee()
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                val terminalId = db.seed.terminalDeviceEmployee().id

                val response =
                    client.patch("/api/employees/$terminalId/rotation-pool") {
                        bearerAuth(token)
                        setBody(TextContent("""{"inRotationPool":true}""", ContentType.Application.Json))
                    }

                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                assertEquals("VALIDATION_FAILED", testJson.decodeFromString<ProblemDetail>(response.bodyAsText()).code)
                assertFalse(db.seed.employeeById(terminalId).inRotationPool)
            }

        @Test
        fun `a terminal account can always be taken out of the pool`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    db.seed.terminalDeviceEmployee()
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                val terminalId = db.seed.terminalDeviceEmployee().id
                // A row flagged before the guard existed must stay cleanable.
                db.seed.rows.update("employees", mapOf("in_rotation_pool" to true), mapOf("employee_id" to terminalId))

                val response =
                    client.patch("/api/employees/$terminalId/rotation-pool") {
                        bearerAuth(token)
                        setBody(TextContent("""{"inRotationPool":false}""", ContentType.Application.Json))
                    }

                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertFalse(db.seed.employeeById(terminalId).inRotationPool)
            }
    }
}
