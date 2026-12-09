package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * HTTP contract of `GET /api/v1/kassenbuch/cash-count/expected` and `GET /api/v1/kassenbuch/available-cash`
 * (what the fiscal Ladenkasse should hold, and what a book can pay out), plus the 400/403 sides of
 * `PUT /api/v1/config/{shopId}/cash-book-transfer-target` ([FiscalConfigurationRoutesCharacterisationTest] has its
 * success and 404/422 cases).
 *
 * The fixture is one unclosed cash bill of 10.60 (a bill no Z-Bon has closed): the book still reads 0.00, the drawer
 * holds 10.60.
 */
@Tag("testdb")
class KassenbuchCashReadRoutesHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun seedCashBill(db: TestDbScope): Long {
        val employee = db.seed.admin()
        db.seed.manager()
        db.seed.cashier()
        val shopId = db.seed.shop().shopId
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val session = db.seed.tableSession("CR1")
        val now = currentTimeStamp()
        val bill =
            db.fiscalRows.bill(
                employeeId = employee.id,
                tableSessionId = session.sessionId,
                billNumber = "CR-1",
                billAmount = BigDecimal("10.60"),
                paidAmount = BigDecimal("10.60"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                isTraining = false,
            )
        db.fiscalRows.billVatDetail(bill, vats[0], vatAmount = BigDecimal("1.69"), netAmount = BigDecimal("8.91"), totalAmount = BigDecimal("10.60"))
        db.fiscalRows.payment(bill, cash.id, BigDecimal("10.60"), PaymentStatus.COMPLETED, now, "EUR")
        return shopId
    }

    @Test
    fun `expected cash is book balance plus the cash of unclosed bills, to the cent`() =
        testDbApp(setupData = { db -> seedCashBill(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/v1/kassenbuch/cash-count/expected") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals("0.00", body.getValue("bookBalance").jsonPrimitive.content)
            assertEquals("10.60", body.getValue("unbookedCashTakings").jsonPrimitive.content)
            assertEquals("10.60", body.getValue("expectedCash").jsonPrimitive.content)
        }

    @Test
    fun `expected cash of an empty till is all zero`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val body = obj(client.get("/api/v1/kassenbuch/cash-count/expected") { bearerAuth(token) }.bodyAsText())
            assertEquals("0.00", body.getValue("bookBalance").jsonPrimitive.content)
            assertEquals("0.00", body.getValue("unbookedCashTakings").jsonPrimitive.content)
            assertEquals("0.00", body.getValue("expectedCash").jsonPrimitive.content)
        }

    @Test
    fun `available cash of the fiscal book includes the takings, a funded safe only its own balance`() {
        var tresorId = 0L
        testDbApp(setupData = { db ->
            val shopId = seedCashBill(db)
            tresorId = db.seed.cashBook(shopId, "Tresor", isFiscal = false, datevAccount = "1360").id
            db.seed.fundCashBook(shopId, db.seed.employeeByUsername("admin").id, "40.00", cashBookId = tresorId)
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val fiscal = client.get("/api/v1/kassenbuch/available-cash") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, fiscal.status, fiscal.bodyAsText())
            val f = obj(fiscal.bodyAsText())
            assertEquals("0.00", f.getValue("bookBalance").jsonPrimitive.content)
            assertEquals("10.60", f.getValue("unbookedCashTakings").jsonPrimitive.content)
            assertEquals("10.60", f.getValue("availableCash").jsonPrimitive.content)

            val tresor = client.get("/api/v1/kassenbuch/available-cash?cashBookId=$tresorId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, tresor.status, tresor.bodyAsText())
            val t = obj(tresor.bodyAsText())
            assertEquals(tresorId, t.getValue("cashBookId").jsonPrimitive.long)
            assertEquals("40.00", t.getValue("bookBalance").jsonPrimitive.content)
            assertEquals("0.00", t.getValue("unbookedCashTakings").jsonPrimitive.content, "takings never count in another book")
            assertEquals("40.00", t.getValue("availableCash").jsonPrimitive.content)
        }
    }

    @Test
    fun `available cash of an unknown book is 404`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.shop()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.get("/api/v1/kassenbuch/available-cash?cashBookId=999999") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NotFound, res.status, res.bodyAsText())
        }

    @Test
    fun `both reads need a token and CASHBOOK_READ`() =
        testDbApp(setupData = { db -> seedCashBill(db) }) { client, _ ->
            val cashier = TestAuthHelper.loginAsCashier(client)
            for (path in listOf("/api/v1/kassenbuch/cash-count/expected", "/api/v1/kassenbuch/available-cash")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status, path)
                assertEquals(HttpStatusCode.Forbidden, client.get(path) { bearerAuth(cashier) }.status, path)
            }
        }

    @Test
    fun `the transfer target PUT refuses a malformed shop id and a body without a usable value, and a cashier`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.cashier()
            db.seed.shop()
        }) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            val body = TextContent("""{"cashBookId":null}""", ContentType.Application.Json)

            val badShop =
                client.put("/api/v1/config/abc/cash-book-transfer-target") {
                    bearerAuth(admin)
                    setBody(body)
                }
            assertEquals(HttpStatusCode.BadRequest, badShop.status, badShop.bodyAsText())

            val badBody =
                client.put("/api/v1/config/1/cash-book-transfer-target") {
                    bearerAuth(admin)
                    setBody(TextContent("""{"cashBookId":"x"}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.BadRequest, badBody.status, badBody.bodyAsText())

            val denied =
                client.put("/api/v1/config/1/cash-book-transfer-target") {
                    bearerAuth(cashier)
                    setBody(body)
                }
            assertEquals(HttpStatusCode.Forbidden, denied.status)

            val anonymous =
                client.put("/api/v1/config/1/cash-book-transfer-target") {
                    setBody(body)
                }
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
        }
}
