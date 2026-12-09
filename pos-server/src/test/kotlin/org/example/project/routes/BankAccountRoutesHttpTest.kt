package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.statementRow
import org.example.project.testutils.seed.accounting.transactionRow
import org.example.project.testutils.seed.documents.bankAccount
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of the single-account reads, the resolution sweep and the manual statement assignment of
 * `/api/bank-accounts` and `/api/bank-statements` (the list/create half is in `BankAccountRoutesTest`).
 */
@Tag("testdb")
class BankAccountRoutesHttpTest {
    private val ownIban = "DE89370400440532013000"
    private val otherIban = "DE02120300000000202051"

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun base(db: TestDbScope) {
        db.seed.shop()
        db.seed.admin()
        db.seed.manager()
        db.seed.cashier()
    }

    private fun TestDbScope.account(
        iban: String = ownIban,
        bankName: String = "Commerzbank",
    ): Long = seed.bankAccount(seed.firstShop().shopId, iban, bankName).id

    private fun TestDbScope.statement(
        accountId: Long?,
        month: Int,
        opening: String,
        closing: String,
        number: String,
    ): Long =
        seed.statementRow(
            accountIban = null,
            bankAccountId = accountId,
            "statement_number" to number,
            "statement_date" to LocalDateTime(2027, month, 28, 0, 0),
            "period_start" to LocalDateTime(2027, month, 1, 0, 0),
            "period_end" to LocalDateTime(2027, month, 28, 0, 0),
            "opening_balance" to BigDecimal(opening),
            "closing_balance" to BigDecimal(closing),
            "created_at" to LocalDateTime(2027, month, 28, 0, 0),
        )

    private fun TestDbScope.booking(
        statementId: Long,
        day: Int,
        amount: String,
        open: String? = null,
        direction: String = "DEBIT",
        counterparty: String? = null,
    ): Long =
        seed.transactionRow(
            statementId,
            BigDecimal(amount),
            "booking_date" to LocalDateTime(2027, 3, day, 0, 0),
            "value_date" to LocalDateTime(2027, 3, day, 0, 0),
            "open_amount" to open?.let { BigDecimal(it) },
            "credit_debit" to direction,
            "counterparty_name" to counterparty,
        )

    private suspend fun HttpClient.putJson(
        path: String,
        token: String,
        body: String,
    ): HttpResponse =
        put(path) {
            bearerAuth(token)
            setBody(TextContent(body, ContentType.Application.Json))
        }

    @Test
    fun `GET account returns the account with its statement count and continuity breaks`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val january = db.statement(accountId, 1, "0.0000", "100.0000", "2027/01")
            // March opens at 400 although January closed at 100: February is missing, so March is the break.
            val march = db.statement(accountId, 3, "400.0000", "450.0000", "2027/03")
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.get("/api/bank-accounts/$accountId") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(accountId, body.getValue("id").jsonPrimitive.long)
            assertEquals(ownIban, body.getValue("iban").jsonPrimitive.content)
            assertEquals("Commerzbank", body.getValue("bankName").jsonPrimitive.content)
            assertEquals(2, body.getValue("statementCount").jsonPrimitive.int)
            assertEquals(listOf(march), body.getValue("continuityBreaks").jsonArray.map { it.jsonPrimitive.long })
            assertTrue(january < march)
        }

    @Test
    fun `GET account answers 404 for an unknown id and 400 for a malformed one`() =
        testDbApp(setupData = { base(it) }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/bank-accounts/987654") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/bank-accounts/abc") { bearerAuth(token) }.status)
        }

    @Test
    fun `GET statements lists the statements oldest first with the break on the statement that fails to continue`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            db.statement(accountId, 3, "400.0000", "450.0000", "2027/03")
            val january = db.statement(accountId, 1, "0.0000", "100.0000", "2027/01")
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.get("/api/bank-accounts/$accountId/statements") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(accountId, body.getValue("bankAccountId").jsonPrimitive.long)
            assertEquals(ownIban, body.getValue("iban").jsonPrimitive.content)
            val items = body.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf("2027/01", "2027/03"), items.map { it.getValue("statementNumber").jsonPrimitive.content })
            assertEquals(january, items[0].getValue("statementId").jsonPrimitive.long)
            assertEquals(listOf("0.00", "400.00"), items.map { it.getValue("openingBalance").jsonPrimitive.content })
            assertEquals(listOf("100.00", "450.00"), items.map { it.getValue("closingBalance").jsonPrimitive.content })
            assertFalse(items[0].getValue("continuityBreak").jsonPrimitive.boolean)
            assertTrue(items[1].getValue("continuityBreak").jsonPrimitive.boolean)
        }

    @Test
    fun `GET statements of an account without statements is an empty list, unknown and malformed ids are 404 and 400`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val token = TestAuthHelper.loginAsManager(client)

            val empty = client.get("/api/bank-accounts/$accountId/statements") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, empty.status)
            assertEquals(0, obj(empty.bodyAsText()).getValue("items").jsonArray.size)

            assertEquals(HttpStatusCode.NotFound, client.get("/api/bank-accounts/987654/statements") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/bank-accounts/x/statements") { bearerAuth(token) }.status)
        }

    @Test
    fun `GET transactions pages the bookings with exact money strings and the effective residual`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val statementId = db.statement(accountId, 3, "0.0000", "0.0000", "2027/03")
            db.booking(statementId, day = 18, amount = "70.0000", counterparty = "Beitragsservice")
            db.booking(statementId, day = 4, amount = "220.0000", open = "20.0000", counterparty = "Lieferant Mai GmbH")
            db.booking(statementId, day = 9, amount = "5.5000", direction = "CREDIT", counterparty = "Kunde")
            val token = TestAuthHelper.loginAsManager(client)

            val all = client.get("/api/bank-accounts/$accountId/statements/$statementId/transactions") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, all.status, all.bodyAsText())
            val body = obj(all.bodyAsText())
            assertEquals(statementId, body.getValue("statementId").jsonPrimitive.long)
            assertEquals(3, body.getValue("total").jsonPrimitive.int)
            val items = body.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf("Lieferant Mai GmbH", "Kunde", "Beitragsservice"), items.map { it.getValue("counterpartyName").jsonPrimitive.content })
            assertEquals(listOf("220.00", "5.50", "70.00"), items.map { it.getValue("amount").jsonPrimitive.content })
            // 220 with 20 left; the other two have no residual written, so the whole amount is still open.
            assertEquals(listOf("20.00", "5.50", "70.00"), items.map { it.getValue("openAmount").jsonPrimitive.content })
            assertEquals(listOf("DEBIT", "CREDIT", "DEBIT"), items.map { it.getValue("creditDebit").jsonPrimitive.content })

            val page = client.get("/api/bank-accounts/$accountId/statements/$statementId/transactions?limit=1&offset=1") { bearerAuth(token) }
            val paged = obj(page.bodyAsText())
            assertEquals(3, paged.getValue("total").jsonPrimitive.int, "total is the statement's whole count, not the page's")
            assertEquals(1, paged.getValue("offset").jsonPrimitive.int)
            assertEquals(
                "Kunde",
                paged
                    .getValue("items")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("counterpartyName")
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `GET transactions answers 404 for another account's statement and for a malformed id`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val mine = db.account()
            val theirs = db.account(otherIban, "DKB")
            val theirStatement = db.statement(theirs, 3, "0.0000", "0.0000", "T")
            val token = TestAuthHelper.loginAsManager(client)

            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/bank-accounts/$mine/statements/$theirStatement/transactions") { bearerAuth(token) }.status,
                "a statement of another account must answer like one that does not exist",
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/bank-accounts/$mine/statements/987654/transactions") { bearerAuth(token) }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/api/bank-accounts/$mine/statements/abc/transactions") { bearerAuth(token) }.status,
            )
        }

    @Test
    fun `POST resolve claims the unassigned statements whose IBAN matches an own account and is idempotent`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val matching = db.seed.statementRow(accountIban = ownIban, bankAccountId = null)
            db.seed.statementRow(accountIban = "DE00000000000000000000", bankAccountId = null)
            val token = TestAuthHelper.loginAsManager(client)

            val first = client.post("/api/bank-accounts/resolve") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
            assertEquals(1, obj(first.bodyAsText()).getValue("resolved").jsonPrimitive.int)

            val held = client.get("/api/bank-accounts/$accountId/statements") { bearerAuth(token) }
            assertEquals(
                listOf(matching),
                obj(held.bodyAsText()).getValue("items").jsonArray.map {
                    it.jsonObject
                        .getValue("statementId")
                        .jsonPrimitive.long
                },
            )

            val second = client.post("/api/bank-accounts/resolve") { bearerAuth(token) }
            assertEquals(0, obj(second.bodyAsText()).getValue("resolved").jsonPrimitive.int, "a second sweep finds nothing left to claim")
        }

    @Test
    fun `PUT statement account assigns by hand and the assignment survives a resolution sweep`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val statementId = db.seed.statementRow(accountIban = "DE00000000000000000000", bankAccountId = null)
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.putJson("/api/bank-statements/$statementId/account", token, """{"bankAccountId":$accountId}""")

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(accountId, body.getValue("id").jsonPrimitive.long)
            assertEquals(1, body.getValue("statementCount").jsonPrimitive.int)
            assertEquals(
                0,
                obj(client.post("/api/bank-accounts/resolve") { bearerAuth(token) }.bodyAsText()).getValue("resolved").jsonPrimitive.int,
            )
        }

    @Test
    fun `PUT statement account answers 404 for an unknown statement or account and 400 for a bad id or body`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val statementId = db.seed.statementRow(accountIban = null, bankAccountId = null)
            val token = TestAuthHelper.loginAsManager(client)

            assertEquals(
                HttpStatusCode.NotFound,
                client.putJson("/api/bank-statements/987654/account", token, """{"bankAccountId":$accountId}""").status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.putJson("/api/bank-statements/$statementId/account", token, """{"bankAccountId":987654}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.putJson("/api/bank-statements/abc/account", token, """{"bankAccountId":$accountId}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.putJson("/api/bank-statements/$statementId/account", token, """{}""").status,
            )
        }

    @Test
    fun `the single-account reads, the sweep and the assignment need the manager capability`() =
        testDbApp(setupData = { base(it) }) { client, db ->
            val accountId = db.account()
            val statementId = db.seed.statementRow(accountIban = null, bankAccountId = null)
            val cashier = TestAuthHelper.loginAsCashier(client)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/bank-accounts/$accountId").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/bank-accounts/resolve").status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/bank-accounts/$accountId") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/bank-accounts/$accountId/statements") { bearerAuth(cashier) }.status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.get("/api/bank-accounts/$accountId/statements/$statementId/transactions") { bearerAuth(cashier) }.status,
            )
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/bank-accounts/resolve") { bearerAuth(cashier) }.status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.putJson("/api/bank-statements/$statementId/account", cashier, """{"bankAccountId":$accountId}""").status,
            )
        }
}
