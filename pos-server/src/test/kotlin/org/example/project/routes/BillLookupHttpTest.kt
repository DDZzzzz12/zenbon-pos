package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.loginAsAuditor
import org.example.project.testutils.seed.SeededBillSales
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** HTTP contract of `GET /api/v1/bills/{id}` and `GET /api/v1/bills/number/{billNumber}` against a bill made through the real sale route. */
@Tag("testdb")
class BillLookupHttpTest {
    private fun app(block: suspend ApplicationTestBuilder.(HttpClient, TestDbScope, SeededBillSales) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.setTseMode(TseMode.DISABLED)
                db.seed.defaultVatRates()
                db.seed.vat("C", "Zero", "0.0000")
                SeededTippedDay.fiscalTerminal(db.seed, DEVICE_ID, CLIENT_ID)
            },
        ) { client, db -> block(client, db, SeededBillSales(db.seed, DEVICE_ID)) }

    @Test
    fun `a bill is found by its id and by its number`() =
        app { client, db, sales ->
            val sale = sales.employeeTipSale(client)
            val billNumber =
                sale.response
                    .getValue("billNumber")
                    .jsonPrimitive.content
            val token = TestAuthHelper.loginAsAdmin(client)

            val byId = client.get("/api/v1/bills/${sale.billId}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, byId.status, byId.bodyAsText())
            val bill = Json.parseToJsonElement(byId.bodyAsText()).jsonObject
            assertEquals(sale.billId, bill.getValue("billId").jsonPrimitive.long)
            assertEquals(billNumber, bill.getValue("billNumber").jsonPrimitive.content)
            assertEquals("19.50", bill.getValue("billAmount").jsonPrimitive.content)
            assertEquals("1.50", bill.getValue("tips").jsonPrimitive.content)

            val byNumber = client.get("/api/v1/bills/number/$billNumber") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, byNumber.status, byNumber.bodyAsText())
            assertEquals(bill, Json.parseToJsonElement(byNumber.bodyAsText()).jsonObject)
        }

    @Test
    fun `an unknown or malformed id or number is refused`() =
        app { client, db, sales ->
            sales.employeeTipSale(client)
            val token = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/bills/999999") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/bills/number/NO-SUCH-BILL") { bearerAuth(token) }.status)
            val malformed = client.get("/api/v1/bills/abc") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, malformed.status, malformed.bodyAsText())
        }

    @Test
    fun `both lookups need a token, and the read-only auditor may read`() =
        app { client, db, sales ->
            val sale = sales.employeeTipSale(client)
            val billNumber =
                sale.response
                    .getValue("billNumber")
                    .jsonPrimitive.content
            val admin = TestAuthHelper.loginAsAdmin(client)
            val auditor = client.loginAsAuditor(db, admin)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/bills/${sale.billId}").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/bills/number/$billNumber").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/bills/${sale.billId}") { bearerAuth(auditor) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/bills/number/$billNumber") { bearerAuth(auditor) }.status)
        }

    private companion object {
        const val DEVICE_ID = "bill-lookup-device"
        const val CLIENT_ID = "TER-LOOKUP"
    }
}
