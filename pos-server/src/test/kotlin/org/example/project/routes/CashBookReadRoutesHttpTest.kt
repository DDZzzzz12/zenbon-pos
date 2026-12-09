package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

/**
 * HTTP contract of the cash-book reads: `GET /api/v1/kassenbuch/books`, `.../books/{id}/close/preview` and
 * `.../books/{id}/closes`. [CashBookCloseRoutesTest] only proves they are mounted and permission-registered; this
 * class asserts the bodies: each book with its own balance, the preview of a funded safe, the close history after a
 * Kassensturz, and the refusals (fiscal book, nothing to close, unknown or malformed id).
 */
@Tag("testdb")
class CashBookReadRoutesHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `books lists every active book with its own balance and hides inactive ones unless asked`() {
        var tresorId = 0L
        var oldId = 0L
        testDbApp(setupData = { db ->
            val admin = db.seed.admin()
            val shop = db.seed.shop()
            db.seed.fiscalBook(shop.shopId)
            tresorId = db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1360").id
            oldId = db.seed.cashBook(shop.shopId, "Alte Kasse", isFiscal = false, datevAccount = "1361").id
            db.seed.rows.update("cash_book", mapOf("is_active" to false), mapOf("id" to oldId))
            db.seed.fundCashBook(shop.shopId, admin.id, "50.00", cashBookId = tresorId)
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/v1/kassenbuch/books") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val books = Json.parseToJsonElement(res.bodyAsText()).jsonArray.map { it.jsonObject }
            assertEquals(setOf("Ladenkasse", "Tresor"), books.map { it.getValue("name").jsonPrimitive.content }.toSet())
            val tresor = books.single { it.getValue("id").jsonPrimitive.long == tresorId }
            assertEquals("50.00", tresor.getValue("currentBalance").jsonPrimitive.content)
            assertEquals("false", tresor.getValue("isFiscal").jsonPrimitive.content)
            assertEquals("1360", tresor.getValue("datevAccount").jsonPrimitive.content)
            val fiscal = books.single { it.getValue("isFiscal").jsonPrimitive.content == "true" }
            assertEquals("0.00", fiscal.getValue("currentBalance").jsonPrimitive.content, "balances are never summed across books")

            val all = client.get("/api/v1/kassenbuch/books?includeInactive=true") { bearerAuth(token) }
            val ids =
                Json.parseToJsonElement(all.bodyAsText()).jsonArray.map {
                    it.jsonObject
                        .getValue("id")
                        .jsonPrimitive.long
                }
            assertTrue(oldId in ids, "includeInactive returns the deactivated book")
        }
    }

    @Test
    fun `close preview and closes of a funded safe, and the history after a matching Kassensturz`() {
        var tresorId = 0L
        testDbApp(setupData = { db ->
            val admin = db.seed.admin()
            val shop = db.seed.shop()
            tresorId = db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1360").id
            db.seed.fundCashBook(shop.shopId, admin.id, "75.50", cashBookId = tresorId)
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val none = client.get("/api/v1/kassenbuch/books/$tresorId/closes") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, none.status, none.bodyAsText())
            assertEquals(0, Json.parseToJsonElement(none.bodyAsText()).jsonArray.size)

            val preview = client.get("/api/v1/kassenbuch/books/$tresorId/close/preview") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, preview.status, preview.bodyAsText())
            val p = obj(preview.bodyAsText())
            assertEquals(tresorId, p.getValue("cashBookId").jsonPrimitive.long)
            assertEquals("Tresor", p.getValue("cashBookName").jsonPrimitive.content)
            assertEquals("75.50", p.getValue("bookBalance").jsonPrimitive.content)
            assertTrue(p.getValue("periodStart").jsonPrimitive.content <= p.getValue("periodEnd").jsonPrimitive.content)
            assertEquals(0, db.sql.strings("SELECT id FROM cash_book_close").size, "a preview writes nothing")

            val close =
                client.post("/api/v1/kassenbuch/books/$tresorId/close") {
                    bearerAuth(token)
                    setBody(TextContent("""{"countedBalance":"75.50","notes":"Stichtag"}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.Created, close.status, close.bodyAsText())
            val closed = obj(close.bodyAsText())
            assertEquals("75.50", closed.getValue("bookBalance").jsonPrimitive.content)
            assertEquals("75.50", closed.getValue("countedBalance").jsonPrimitive.content)
            assertEquals("0.00", closed.getValue("difference").jsonPrimitive.content)

            val history = client.get("/api/v1/kassenbuch/books/$tresorId/closes") { bearerAuth(token) }
            val rows = Json.parseToJsonElement(history.bodyAsText()).jsonArray.map { it.jsonObject }
            assertEquals(1, rows.size)
            assertEquals("Stichtag", rows[0].getValue("notes").jsonPrimitive.content)
            assertEquals("75.50", rows[0].getValue("countedBalance").jsonPrimitive.content)
        }
    }

    @Test
    fun `preview refuses the fiscal book, an empty never-closed book, an unknown book and a malformed id`() {
        var fiscalId = 0L
        var emptyId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            val shop = db.seed.shop()
            fiscalId = db.seed.fiscalBook(shop.shopId).id
            emptyId = db.seed.cashBook(shop.shopId, "Leer", isFiscal = false, datevAccount = "1362").id
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            for (id in listOf(fiscalId, emptyId)) {
                val res = client.get("/api/v1/kassenbuch/books/$id/close/preview") { bearerAuth(token) }
                assertEquals(HttpStatusCode.UnprocessableEntity, res.status, "book $id -> ${res.bodyAsText()}")
            }
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/kassenbuch/books/999999/close/preview") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/kassenbuch/books/999999/closes") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/kassenbuch/books/abc/close/preview") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/kassenbuch/books/abc/closes") { bearerAuth(token) }.status)
        }
    }

    @Test
    fun `the reads need a token and a capability a cashier lacks`() {
        var bookId = 0L
        testDbApp(setupData = { db ->
            db.seed.cashier()
            bookId = db.seed.cashBook(db.seed.shop().shopId, "Tresor", isFiscal = false, datevAccount = "1360").id
        }) { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)
            for (path in listOf("/api/v1/kassenbuch/books", "/api/v1/kassenbuch/books/$bookId/close/preview", "/api/v1/kassenbuch/books/$bookId/closes")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status, path)
                assertEquals(HttpStatusCode.Forbidden, client.get(path) { bearerAuth(token) }.status, path)
            }
        }
    }
}
