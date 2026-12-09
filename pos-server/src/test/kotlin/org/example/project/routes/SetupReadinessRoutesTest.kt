package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HTTP contract of `GET /api/setup/readiness`: whether the install can take an order. */
@Tag("testdb")
class SetupReadinessRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `a bare install reports nothing ready - no terminal, no TSE, no products, no tables`() =
        testDbApp(setupData = { it.seed.manager() }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.get("/api/setup/readiness") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertFalse(body.getValue("hasFiscalTerminal").jsonPrimitive.boolean)
            assertFalse(body.getValue("tseCommissioned").jsonPrimitive.boolean)
            assertEquals(0L, body.getValue("productCount").jsonPrimitive.long)
            assertEquals(0L, body.getValue("tableCount").jsonPrimitive.long)
        }

    @Test
    fun `products and tables are counted`() =
        testDbApp(setupData = { db ->
            db.seed.manager()
            val category = db.seed.category(name = "Drinks")
            db.seed.product(categoryId = category.id, name = "Cola", productNumber = "RDY-1", price = "4.5000")
            db.seed.product(categoryId = category.id, name = "Fanta", productNumber = "RDY-2", price = "4.5000")
            db.seed.tableWithSessionRef("RDY")
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val body = obj(client.get("/api/setup/readiness") { bearerAuth(token) }.bodyAsText())

            assertEquals(2L, body.getValue("productCount").jsonPrimitive.long)
            assertEquals(1L, body.getValue("tableCount").jsonPrimitive.long)
            assertTrue(body.containsKey("restaurantMode"))
        }

    @Test
    fun `needs the manager capability, unlike the public status endpoint`() =
        testDbApp(setupData = { it.seed.cashier() }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/setup/readiness").status)
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/setup/readiness") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/setup/status").status)
        }
}
