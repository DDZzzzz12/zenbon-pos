package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.invoicing.issuedSalesInvoice
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** HTTP contract of `GET /api/allocations/open-sales-invoices`, the AR picker of the Zuordnung editor. */
@Tag("testdb")
class OpenSalesInvoicesRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `lists the issued invoices that still expect money with exact money strings and pages`() {
        val ids = mutableListOf<Long>()
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.manager()
            ids += db.seed.issuedSalesInvoice(BigDecimal("119.0000"), "RG-2027-00001")
            ids += db.seed.issuedSalesInvoice(BigDecimal("40.5000"), "RG-2027-00002")
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.get("/api/allocations/open-sales-invoices") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(2, body.getValue("total").jsonPrimitive.int)
            val items = body.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(ids.toSet(), items.map { it.getValue("salesInvoiceId").jsonPrimitive.long }.toSet())
            val byNumber = items.associateBy { it.getValue("invoiceNumber").jsonPrimitive.content }
            assertEquals(
                "119.0000",
                byNumber
                    .getValue("RG-2027-00001")
                    .getValue("openAmount")
                    .jsonPrimitive.content,
            )
            assertEquals(
                "40.5000",
                byNumber
                    .getValue("RG-2027-00002")
                    .getValue("openAmount")
                    .jsonPrimitive.content,
            )
            assertEquals(
                "Musterfirma GmbH",
                byNumber
                    .getValue("RG-2027-00001")
                    .getValue("debtorName")
                    .jsonPrimitive.content,
            )

            val page = obj(client.get("/api/allocations/open-sales-invoices?limit=1&offset=1") { bearerAuth(token) }.bodyAsText())
            assertEquals(1, page.getValue("items").jsonArray.size)
            assertEquals(2, page.getValue("total").jsonPrimitive.int, "total is the whole count, not the page's")
        }
    }

    @Test
    fun `an unknown debtor narrows to an empty page and a malformed debtorId is 400`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.manager()
            db.seed.issuedSalesInvoice(BigDecimal("10.0000"))
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            val empty = obj(client.get("/api/allocations/open-sales-invoices?debtorId=987654") { bearerAuth(token) }.bodyAsText())
            assertEquals(0, empty.getValue("total").jsonPrimitive.int)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/allocations/open-sales-invoices?debtorId=abc") { bearerAuth(token) }.status)
        }

    @Test
    fun `needs the manager capability`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.cashier()
        }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/allocations/open-sales-invoices").status)
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/allocations/open-sales-invoices") { bearerAuth(cashier) }.status)
        }
}
