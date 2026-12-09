package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HTTP contract of the two read endpoints `GET /api/admin/permission-groups` and `.../capabilities`. */
@Tag("testdb")
class PermissionGroupReadRoutesTest {
    @Test
    fun `the list reports every seeded group with its capabilities and member count`() =
        testDbApp(setupData = {
            it.seed.admin()
            it.seed.cashier()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/admin/permission-groups") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val groups = Json.parseToJsonElement(res.bodyAsText()).jsonArray.map { it.jsonObject }
            val byCode = groups.associateBy { it.getValue("code").jsonPrimitive.content }
            assertTrue(byCode.keys.containsAll(listOf("ADMIN", "MANAGER", "CASHIER", "ACCOUNTANT", "AUDITOR")), "${byCode.keys}")
            val admin = byCode.getValue("ADMIN")
            assertTrue(admin.getValue("isSystem").jsonPrimitive.boolean)
            assertFalse(admin.getValue("isDeletable").jsonPrimitive.boolean)
            assertTrue(
                admin
                    .getValue("capabilities")
                    .jsonArray
                    .map { it.jsonPrimitive.content }
                    .contains("PERMISSION_ADMIN"),
            )
            assertEquals(1, admin.getValue("memberCount").jsonPrimitive.int)
            assertEquals(
                1,
                byCode
                    .getValue("CASHIER")
                    .getValue("memberCount")
                    .jsonPrimitive.int,
            )
            assertEquals(
                0,
                byCode
                    .getValue("AUDITOR")
                    .getValue("memberCount")
                    .jsonPrimitive.int,
            )
        }

    @Test
    fun `the capability catalogue lists every capability and flags the reserved ones as not assignable`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/admin/permission-groups/capabilities") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val catalogue =
                Json
                    .parseToJsonElement(res.bodyAsText())
                    .jsonObject
                    .getValue("capabilities")
                    .jsonArray
                    .associate {
                        it.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content to
                            it.jsonObject
                                .getValue("assignable")
                                .jsonPrimitive.boolean
                    }
            assertEquals(false, catalogue["PERMISSION_ADMIN"])
            assertEquals(true, catalogue["ORDER_READ"])
            assertTrue(catalogue.size > 50, "the whole capability set is offered, got ${catalogue.size}")
        }

    @Test
    fun `both reads need PERMISSION_ADMIN`() =
        testDbApp(setupData = { it.seed.manager() }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/admin/permission-groups").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/admin/permission-groups/capabilities").status)
            val manager = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/admin/permission-groups") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/admin/permission-groups/capabilities") { bearerAuth(manager) }.status)
        }
}
