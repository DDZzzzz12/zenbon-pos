package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HTTP contract of `/api/promotions`: create and its validation, read, update, deactivate, usage and the capability split. */
@Tag("testdb")
class PromotionRoutesTest {
    private val billWide = """{"name":"Happy Hour","discountType":"PERCENTAGE","discountValue":"10","scope":"BILL_WIDE","validFrom":"2020-01-01T00:00:00"}"""

    private suspend fun HttpClient.send(
        method: String,
        path: String,
        token: String,
        json: String,
    ): HttpResponse {
        val body = TextContent(json, ContentType.Application.Json)
        return when (method) {
            "POST" ->
                post(path) {
                    bearerAuth(token)
                    setBody(body)
                }
            "PUT" ->
                put(path) {
                    bearerAuth(token)
                    setBody(body)
                }
            else -> error("unsupported $method")
        }
    }

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun names(text: String) =
        Json.parseToJsonElement(text).jsonArray.map {
            it.jsonObject
                .getValue("name")
                .jsonPrimitive.content
        }

    private suspend fun HttpClient.create(
        token: String,
        json: String,
    ): Long {
        val res = send("POST", "/api/promotions", token, json)
        assertEquals(HttpStatusCode.Created, res.status, res.bodyAsText())
        return obj(res.bodyAsText()).getValue("id").jsonPrimitive.long
    }

    @Test
    fun `create returns 201 with the stored values, and get by id returns the same`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val created = client.send("POST", "/api/promotions", token, billWide)
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val body = obj(created.bodyAsText())
            assertEquals("Happy Hour", body.getValue("name").jsonPrimitive.content)
            assertEquals("PERCENTAGE", body.getValue("discountType").jsonPrimitive.content)
            assertEquals("BILL_WIDE", body.getValue("scope").jsonPrimitive.content)
            assertTrue(body.getValue("isActive").jsonPrimitive.boolean)
            assertEquals("ADM001", body.getValue("createdBy").jsonPrimitive.content)
            val id = body.getValue("id").jsonPrimitive.long

            val read = client.get("/api/promotions/$id") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, read.status)
            assertEquals(id, obj(read.bodyAsText()).getValue("id").jsonPrimitive.long)
            assertEquals(body.getValue("discountValue"), obj(read.bodyAsText()).getValue("discountValue"))
        }

    @Test
    fun `an item promotion needs a target product, and a fixed amount may not exceed its price`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
            db.seed.defaultVatRates()
            val category = db.seed.category("Getränke")
            db.seed.product(category.id, name = "Cola", productNumber = "C1", price = "3.5000")
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val cola = db.seed.productByNumber("C1").id

            val noTarget =
                client.send(
                    "POST",
                    "/api/promotions",
                    token,
                    """{"name":"X","discountType":"FIXED_AMOUNT","discountValue":"1","scope":"ITEM_SPECIFIC","validFrom":"2020-01-01T00:00:00"}""",
                )
            assertEquals(HttpStatusCode.BadRequest, noTarget.status, noTarget.bodyAsText())

            val tooMuch =
                client.send(
                    "POST",
                    "/api/promotions",
                    token,
                    """{"name":"X","discountType":"FIXED_AMOUNT","discountValue":"3.51","scope":"ITEM_SPECIFIC","targetProductId":$cola,"validFrom":"2020-01-01T00:00:00"}""",
                )
            assertEquals(HttpStatusCode.BadRequest, tooMuch.status, tooMuch.bodyAsText())

            val exact =
                client.send(
                    "POST",
                    "/api/promotions",
                    token,
                    """{"name":"Cola gratis-ish","discountType":"FIXED_AMOUNT","discountValue":"3.50","scope":"ITEM_SPECIFIC","targetProductId":$cola,"validFrom":"2020-01-01T00:00:00"}""",
                )
            assertEquals(HttpStatusCode.Created, exact.status, exact.bodyAsText())
            assertEquals(cola, obj(exact.bodyAsText()).getValue("targetProductId").jsonPrimitive.long)

            val unknownProduct =
                client.send(
                    "POST",
                    "/api/promotions",
                    token,
                    """{"name":"X","discountType":"PERCENTAGE","discountValue":"5","scope":"ITEM_SPECIFIC","targetProductId":999999,"validFrom":"2020-01-01T00:00:00"}""",
                )
            assertEquals(HttpStatusCode.NotFound, unknownProduct.status, unknownProduct.bodyAsText())

            val freeBillWide =
                client.send(
                    "POST",
                    "/api/promotions",
                    token,
                    """{"name":"X","discountType":"FREE_ITEM","discountValue":"0","scope":"BILL_WIDE","validFrom":"2020-01-01T00:00:00"}""",
                )
            assertEquals(HttpStatusCode.BadRequest, freeBillWide.status, freeBillWide.bodyAsText())
        }

    @Test
    fun `create refuses a percentage outside 0 to 100, a bad window and a malformed body`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val over = client.send("POST", "/api/promotions", token, billWide.replace("\"10\"", "\"100.01\""))
            assertEquals(HttpStatusCode.UnprocessableEntity, over.status, over.bodyAsText())
            val negative = client.send("POST", "/api/promotions", token, billWide.replace("\"10\"", "\"-1\""))
            assertEquals(HttpStatusCode.UnprocessableEntity, negative.status, negative.bodyAsText())
            val full = client.send("POST", "/api/promotions", token, billWide.replace("\"10\"", "\"100\""))
            assertEquals(HttpStatusCode.Created, full.status, full.bodyAsText())

            val window = billWide.replace("}", ""","validUntil":"2019-12-31T00:00:00"}""")
            assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/promotions", token, window).status)
            val badType = billWide.replace("PERCENTAGE", "HALF_PRICE")
            assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/promotions", token, badType).status)
            val badDate = billWide.replace("2020-01-01T00:00:00", "gestern")
            assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/promotions", token, badDate).status)
            val blankName = billWide.replace("Happy Hour", " ")
            assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/promotions", token, blankName).status)
            assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/promotions", token, "{not json").status)

            val all = client.get("/api/promotions/all") { bearerAuth(token) }
            assertEquals(listOf("Happy Hour"), names(all.bodyAsText()), "only the valid 100 % promotion was stored")
        }

    @Test
    fun `update changes the named fields only and checks the window against the stored end`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.create(token, billWide.replace("}", ""","validUntil":"2030-01-01T00:00:00"}"""))

            val renamed = client.send("PUT", "/api/promotions/$id", token, """{"name":"Late Hour","combinable":false}""")
            assertEquals(HttpStatusCode.OK, renamed.status, renamed.bodyAsText())
            val body = obj(renamed.bodyAsText())
            assertEquals("Late Hour", body.getValue("name").jsonPrimitive.content)
            assertEquals(false, body.getValue("combinable").jsonPrimitive.boolean)
            assertEquals("PERCENTAGE", body.getValue("discountType").jsonPrimitive.content)
            assertEquals(
                "2030-01-01T00:00",
                body
                    .getValue("validUntil")
                    .jsonPrimitive.content
                    .take(16),
            )

            val pastEnd = client.send("PUT", "/api/promotions/$id", token, """{"validFrom":"2031-01-01T00:00:00"}""")
            assertEquals(HttpStatusCode.BadRequest, pastEnd.status, pastEnd.bodyAsText())
            val blank = client.send("PUT", "/api/promotions/$id", token, """{"name":""}""")
            assertEquals(HttpStatusCode.BadRequest, blank.status)
            assertEquals(HttpStatusCode.NotFound, client.send("PUT", "/api/promotions/999999", token, """{"name":"Y"}""").status)
            assertEquals(HttpStatusCode.BadRequest, client.send("PUT", "/api/promotions/abc", token, """{"name":"Y"}""").status)
            assertEquals(HttpStatusCode.BadRequest, client.send("PUT", "/api/promotions/$id", token, "[]").status)
        }

    @Test
    fun `the till list holds active and current promotions, the management list holds all`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            client.create(token, billWide)
            val ended = client.create(token, billWide.replace("Happy Hour", "Ended").replace("}", ""","validUntil":"2020-06-01T00:00:00"}"""))
            client.create(token, billWide.replace("Happy Hour", "Future").replace("2020-01-01T00:00:00", "2999-01-01T00:00:00"))
            val stopped = client.create(token, billWide.replace("Happy Hour", "Stopped"))

            val deactivate = client.delete("/api/promotions/$stopped") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, deactivate.status)

            val active = client.get("/api/promotions") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, active.status)
            assertEquals(listOf("Happy Hour"), names(active.bodyAsText()))

            val all = names(client.get("/api/promotions/all") { bearerAuth(token) }.bodyAsText())
            assertEquals(setOf("Happy Hour", "Ended", "Future", "Stopped"), all.toSet())

            val kept = obj(client.get("/api/promotions/$stopped") { bearerAuth(token) }.bodyAsText())
            assertEquals(false, kept.getValue("isActive").jsonPrimitive.boolean, "deactivation keeps the row")
            assertTrue(ended > 0)
        }

    @Test
    fun `usage of an unused promotion is zero, and unknown or malformed ids are refused`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.create(token, billWide)
            val usage = client.get("/api/promotions/$id/usage") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, usage.status, usage.bodyAsText())
            val body = obj(usage.bodyAsText())
            assertEquals(id, body.getValue("promotionId").jsonPrimitive.long)
            assertEquals(0L, body.getValue("timesUsed").jsonPrimitive.long)

            for (path in listOf("/api/promotions/999999", "/api/promotions/999999/usage")) {
                assertEquals(HttpStatusCode.NotFound, client.get(path) { bearerAuth(token) }.status, path)
            }
            assertEquals(HttpStatusCode.NotFound, client.delete("/api/promotions/999999") { bearerAuth(token) }.status)
            for (path in listOf("/api/promotions/abc", "/api/promotions/abc/usage")) {
                assertEquals(HttpStatusCode.BadRequest, client.get(path) { bearerAuth(token) }.status, path)
            }
            assertEquals(HttpStatusCode.BadRequest, client.delete("/api/promotions/abc") { bearerAuth(token) }.status)
        }

    @Test
    fun `a cashier sees the till list only, and no token is 401`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.cashier()
            db.seed.shop()
        }) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val id = client.create(admin, billWide)
            val cashier = TestAuthHelper.loginAsCashier(client)

            val active = client.get("/api/promotions") { bearerAuth(cashier) }
            assertEquals(HttpStatusCode.OK, active.status)
            assertEquals(listOf("Happy Hour"), names(active.bodyAsText()))

            for (path in listOf("/api/promotions/all", "/api/promotions/$id", "/api/promotions/$id/usage")) {
                assertEquals(HttpStatusCode.Forbidden, client.get(path) { bearerAuth(cashier) }.status, path)
            }
            assertEquals(HttpStatusCode.Forbidden, client.send("POST", "/api/promotions", cashier, billWide).status)
            assertEquals(HttpStatusCode.Forbidden, client.send("PUT", "/api/promotions/$id", cashier, """{"name":"Y"}""").status)
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/promotions/$id") { bearerAuth(cashier) }.status)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/promotions").status)
        }
}
