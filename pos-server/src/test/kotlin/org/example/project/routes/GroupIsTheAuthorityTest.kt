package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.groupCapabilityResolver
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The `permission_group` table is the authority — for stations as well as for people.
 *
 * Two review findings were deferred to this stage on the grounds that they were "correct today and
 * wrong the moment groups are editable". Both are fixed here, and both are the same mistake: reading
 * the COMPILED definitions where the DATABASE is what actually decides.
 *
 *  - The route plugin resolved a login-less station through `CapabilityBundles.forRole(...)`, so an
 *    operator narrowing the TERMINAL_DEVICE group would have seen it apply to every employee and to
 *    not one station.
 *  - `assignPermissionGroup` validated the actor's authority against `CapabilityBundles`, so once a
 *    group is editable it would check a set nobody would be granted — and reject an
 *    operator-created group outright, since that exists only as a row.
 */
@DisplayName("The permission group is the authority")
@Tag("testdb")
class GroupIsTheAuthorityTest {
    private fun idOf(
        db: TestDbScope,
        username: String,
    ) = db.seed
        .employeeByUsername(username)
        .id
        .toString()

    private fun removeCapabilityFromGroup(
        db: TestDbScope,
        code: String,
        capability: Capability,
    ) {
        val groupId = db.sql.long("SELECT id FROM permission_group WHERE code = ?", code)
        db.seed.rows.delete("permission_group_capability", mapOf("group_id" to groupId, "capability" to capability.name))
    }

    @Test
    fun `a station resolves through the group table, not the compiled bundle`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { _, db ->
            // Edit the row the way Stage 5's API will, then ask the resolver what TERMINAL_DEVICE
            // confers. Reading the bundle would still answer ORDER_WRITE, because the bundle is
            // compiled in and cannot change.
            val resolver = db.groupCapabilityResolver()
            runBlocking {
                assertTrue(
                    Capability.ORDER_WRITE in resolver.forGroupCode(EmployeeRole.TERMINAL_DEVICE.name)!!,
                    "precondition: a station may place an order",
                )
            }

            removeCapabilityFromGroup(db, EmployeeRole.TERMINAL_DEVICE.name, Capability.ORDER_WRITE)
            resolver.invalidateAll()

            runBlocking {
                assertFalse(
                    Capability.ORDER_WRITE in resolver.forGroupCode(EmployeeRole.TERMINAL_DEVICE.name)!!,
                    "an edit to the group row must reach a login-less station — this is the finding",
                )
            }
        }

    @Test
    fun `invalidateAll clears the group cache as well as the employee cache`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { _, db ->
            // A version that cleared only the employee map would leave every station resolving the
            // OLD group after an edit — the same shape as the conditional eviction that once left
            // revoked stations working until restart.
            val resolver = db.groupCapabilityResolver()
            runBlocking { resolver.forGroupCode(EmployeeRole.CASHIER.name) }

            removeCapabilityFromGroup(db, EmployeeRole.CASHIER.name, Capability.BILL_WRITE)
            runBlocking {
                assertTrue(
                    Capability.BILL_WRITE in resolver.forGroupCode(EmployeeRole.CASHIER.name)!!,
                    "still cached, which is the point of the cache",
                )
            }

            resolver.invalidateAll()
            runBlocking {
                assertFalse(Capability.BILL_WRITE in resolver.forGroupCode(EmployeeRole.CASHIER.name)!!)
            }
        }

    @Test
    fun `an unknown group code resolves to null rather than to the bundle`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { _, db ->
            // Fails closed. A fallback to `CapabilityBundles` is exactly what let the two
            // authorities diverge, so a missing row must be a refusal and not a silent substitution.
            val resolver = db.groupCapabilityResolver()
            runBlocking { assertEquals(null, resolver.forGroupCode("A_GROUP_NOBODY_SEEDED")) }
        }

    @Test
    fun `assignment validates against the row, so an operator-created group is assignable`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.manager(employeeNumber = "AUT001", username = "target")
            },
        ) { client, db ->
            // A group that exists ONLY as a row — no compiled definition. Before this change the
            // service looked it up in `CapabilityBundles.definitions()` and answered "Unknown
            // permission group", which would have made every Stage 5 group unusable the moment it
            // was created.
            // SELF_READ as well as DOCUMENT_READ. A group without SELF_READ cannot read its own
            // profile — correct, and it made the first version of this test fail on
            // `/api/auth/me` rather than on anything to do with the finding.
            val created =
                db.seed.write {
                    db.seed.repository<PermissionGroupRepository>().createGroup(
                        code = "OPERATOR_MADE",
                        name = "Operator Made",
                        description = "created through the API, not seeded",
                        capabilities = setOf(Capability.SELF_READ, Capability.DOCUMENT_READ),
                    )
                }
            assertTrue(created)

            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.put("/api/employees/${idOf(db, "target")}/permission-group") {
                    bearerAuth(token)
                    setBody(TextContent("""{"groupCode":"OPERATOR_MADE"}""", ContentType.Application.Json))
                }

            assertEquals(HttpStatusCode.OK, response.status, "a group that exists as a row must be assignable")

            // And it takes effect: the target now holds only what that row confers.
            val targetToken = TestAuthHelper.loginAs(client, "target")
            val me = client.get("/api/auth/me") { bearerAuth(targetToken) }
            assertEquals(HttpStatusCode.OK, me.status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.get("/api/employees/summary") { bearerAuth(targetToken) }.status,
                "role MANAGER would allow this; the operator-made group confers no EMPLOYEE_READ",
            )
        }
}
