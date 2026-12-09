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
import org.example.project.testutils.seed.documents.creditorRow
import org.example.project.testutils.seed.documents.partnerRow
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HTTP contract of `GET /api/partners/{id}`: one party, 404/400 refusals and the creditor-read capability. */
@Tag("testdb")
class PartnerDetailRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `returns the party with its roles`() {
        var partnerId = 0L
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
            partnerId = db.seed.partnerRow(db.seed.firstShop().shopId, "Getraenke Mueller GmbH", city = "Bonn", vatId = "DE123456789")
            db.seed.creditorRow(partnerId)
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/partners/$partnerId") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(partnerId, body.getValue("id").jsonPrimitive.long)
            assertEquals("Getraenke Mueller GmbH", body.getValue("name").jsonPrimitive.content)
            assertEquals("Bonn", body.getValue("city").jsonPrimitive.content)
            assertEquals("DE123456789", body.getValue("vatId").jsonPrimitive.content)
            assertTrue(body.getValue("hasCreditorRole").jsonPrimitive.boolean)
            assertFalse(body.getValue("hasDebtorRole").jsonPrimitive.boolean)
        }
    }

    @Test
    fun `answers 404 for an unknown id and 400 for a malformed one`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/partners/987654") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/partners/abc") { bearerAuth(token) }.status)
        }

    @Test
    fun `needs the creditor-read capability`() {
        var partnerId = 0L
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.cashier()
            partnerId = db.seed.partnerRow(db.seed.firstShop().shopId, "Lieferant")
        }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/partners/$partnerId").status)
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/partners/$partnerId") { bearerAuth(cashier) }.status)
        }
    }
}
