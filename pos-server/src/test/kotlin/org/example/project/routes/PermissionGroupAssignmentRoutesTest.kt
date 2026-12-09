package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.error.ProblemDetail
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.assertStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `PUT /api/employees/{id}/permission-group` — Stage 3's one new route.
 *
 * The route is what makes `ACCOUNTANT`, `AUDITOR` and `ORDER_ONLY` reachable at all: an employee's
 * group is otherwise derived from their four-value `role`, so a purpose-built group could never hold
 * a member.
 *
 * **One guardrail is deliberately untested here** — "the actor must hold every capability the target
 * group confers". It is unreachable today and cannot be provoked through the route: only `ADMIN`
 * holds `PERMISSION_ADMIN`, and the `ADMIN` group is every capability by construction, so the
 * difference set is always empty. It was written anyway because Stage 5 widens who may hold
 * `PERMISSION_ADMIN`, and a guardrail added after that widening is a guardrail that was missing in
 * between. Stage 5 must add its test along with the widening.
 */
@DisplayName("Permission group assignment")
@Tag("testdb")
class PermissionGroupAssignmentRoutesTest {
    private fun idOf(
        db: TestDbScope,
        username: String,
    ) = db.seed.employeeByUsername(username).id

    private fun groupCodeOf(
        db: TestDbScope,
        employeeId: UUID,
    ): String? =
        db.sql
            .strings(
                "SELECT g.code FROM employee_permission_group m JOIN permission_group g ON g.id = m.group_id WHERE m.employee_id = ?",
                employeeId,
            ).singleOrNull()

    private fun body(code: String) = TextContent("""{"groupCode":"$code"}""", ContentType.Application.Json)

    @Test
    fun `an admin can move an employee into a purpose-built group`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC001", username = "bookkeeper")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper")

            // Created as a MANAGER, so the role-derived assignment put them in MANAGER.
            assertEquals("MANAGER", groupCodeOf(db, target))

            val response =
                client.put("/api/employees/$target/permission-group") {
                    bearerAuth(token)
                    setBody(body("ACCOUNTANT"))
                }
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("ACCOUNTANT"))

            assertEquals("ACCOUNTANT", groupCodeOf(db, target), "the assignment must be persisted")
        }

    @Test
    fun `an explicit assignment survives an unrelated employee edit`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC002", username = "bookkeeper2")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper2")

            client.put("/api/employees/$target/permission-group") {
                bearerAuth(token)
                setBody(body("AUDITOR"))
            }
            assertEquals("AUDITOR", groupCodeOf(db, target))

            // The defect this guards: `assignPermissionGroup` used to re-derive the group from `role`
            // on EVERY update, so changing a note would silently revoke the auditor's access with
            // nothing in the log to explain it.
            val edit =
                client.put("/api/employees/$target") {
                    bearerAuth(token)
                    setBody(TextContent("""{"notes":"unrelated edit"}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.OK, edit.status)
            assertEquals("AUDITOR", groupCodeOf(db, target), "an unrelated edit must not reset the group")
        }

    @Test
    fun `a genuine role change still wins over an explicit assignment`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC003", username = "bookkeeper3")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper3")

            client.put("/api/employees/$target/permission-group") {
                bearerAuth(token)
                setBody(body("AUDITOR"))
            }

            // Moving someone to CASHIER must not leave them holding an auditor's reads. The clobber
            // fix narrows WHEN the group is re-derived; it does not stop a role change re-deriving it.
            val edit =
                client.put("/api/employees/$target") {
                    bearerAuth(token)
                    setBody(TextContent("""{"role":"CASHIER"}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.OK, edit.status)
            assertEquals("CASHIER", groupCodeOf(db, target), "a role change must re-derive the group")
        }

    @Test
    fun `an unknown group code is rejected rather than silently unassigning`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC004", username = "bookkeeper4")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper4")

            assertStatus(HttpStatusCode.BadRequest) {
                client.put("/api/employees/$target/permission-group") {
                    bearerAuth(token)
                    setBody(body("ACCOUNTENT")) // typo, one letter
                }
            }
            // An unassigned employee resolves to NO capabilities and can reach nothing — failing
            // closed, but with nothing for an operator to go on. Rejecting is the kinder failure.
            assertEquals("MANAGER", groupCodeOf(db, target), "a rejected assignment must change nothing")
        }

    @Test
    fun `an admin cannot change their own group`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val self = idOf(db, "admin")

            // Escalation is not the hazard — only ADMIN reaches this route and ADMIN already holds
            // everything. Self-DEMOTION is: undoing it needs the PERMISSION_ADMIN just given away.
            assertStatus(HttpStatusCode.Forbidden) {
                client.put("/api/employees/$self/permission-group") {
                    bearerAuth(token)
                    setBody(body("ORDER_ONLY"))
                }
            }
            assertEquals("ADMIN", groupCodeOf(db, self))
        }

    @Test
    fun `a manager cannot hand out permission groups`() =
        testDbApp(
            setupData = { db ->
                db.seed.manager()
                db.seed.manager(employeeNumber = "ACC005", username = "bookkeeper5")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val target = idOf(db, "bookkeeper5")

            // PERMISSION_ADMIN is RESERVED, so only ADMIN holds it. Deliberately not EMPLOYEE_WRITE:
            // a manager who may edit staff records must not thereby be able to grant capabilities.
            assertStatus(HttpStatusCode.Forbidden) {
                client.put("/api/employees/$target/permission-group") {
                    bearerAuth(token)
                    setBody(body("ACCOUNTANT"))
                }
            }
        }

    @Test
    fun `the employee response reports which group they belong to`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC006", username = "bookkeeper6")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper6")

            // Without this the adminApp staff screen has nothing to display: the group is the
            // authority for what an employee may reach, and the response used to omit it entirely.
            assertTrue(
                client.get("/api/employees/$target") { bearerAuth(token) }.bodyAsText().contains("\"permissionGroupCode\":\"MANAGER\""),
            )

            client.put("/api/employees/$target/permission-group") {
                bearerAuth(token)
                setBody(body("ACCOUNTANT"))
            }

            assertTrue(
                client.get("/api/employees/$target") { bearerAuth(token) }.bodyAsText().contains("\"permissionGroupCode\":\"ACCOUNTANT\""),
                "the response must reflect the new group, not the role-derived one",
            )
        }

    @Test
    fun `assigning an unknown employee is a 404`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertStatus(HttpStatusCode.NotFound) {
                client.put("/api/employees/${UUID.randomUUID()}/permission-group") {
                    bearerAuth(token)
                    setBody(body("ACCOUNTANT"))
                }
            }
        }

    @Test
    fun `the terminal-device group cannot be handed to a person`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC007", username = "bookkeeper7")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper7")

            // The ROLE half of this pair is already guarded (`guardRoleChange`). Without the matching
            // GROUP guard the same identity stayed reachable by the other half: the group is what
            // actually confers capabilities since Stage 2a, so this handed a person the shared
            // order-station's whole set while their role still read MANAGER.
            val response =
                client.put("/api/employees/$target/permission-group") {
                    bearerAuth(token)
                    setBody(body("TERMINAL_DEVICE"))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals("VALIDATION_FAILED", testJson.decodeFromString<ProblemDetail>(response.bodyAsText()).code)
            assertEquals("MANAGER", groupCodeOf(db, target), "a rejected assignment must change nothing")
        }

    @Test
    fun `the terminal-device group is refused whatever case it is written in`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC008", username = "bookkeeper8")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper8")

            val response =
                client.put("/api/employees/$target/permission-group") {
                    bearerAuth(token)
                    setBody(body("terminal_device"))
                }

            // A lower-case code is refused today as well — but as an UNKNOWN group, because codes are
            // matched exactly. Asserting the guard's OWN sentence is what tells the two apart, so this
            // fails if the guard is dropped and that incidental rejection is left to stand in for it.
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            val problem = testJson.decodeFromString<ProblemDetail>(response.bodyAsText())
            assertTrue(
                problem.detail.orEmpty().contains("reserved for the shared order-station account"),
                "expected the reservation guard, got: ${problem.detail}",
            )
            assertEquals("MANAGER", groupCodeOf(db, target))
        }

    @Test
    fun `ORDER_ONLY stays assignable to a person`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "ACC009", username = "bookkeeper9")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val target = idOf(db, "bookkeeper9")

            // ORDER_ONLY is a strict SUBSET of TERMINAL_DEVICE (CapabilityBundles), so a guard keyed on
            // capability overlap rather than on the group code would refuse this one too — and
            // order-taking staff are exactly who the group was built for.
            val response =
                client.put("/api/employees/$target/permission-group") {
                    bearerAuth(token)
                    setBody(body("ORDER_ONLY"))
                }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals("ORDER_ONLY", groupCodeOf(db, target))
        }
}
