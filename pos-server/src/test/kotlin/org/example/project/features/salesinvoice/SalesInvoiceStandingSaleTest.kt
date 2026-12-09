package org.example.project.features.salesinvoice

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.error.ProblemDetail
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.invoicing.updateSalesInvoice
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.stornoOf
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * An Ausgangsrechnung renders a STANDING SALE — the original of a sale that was not stornoed. A
 * Storno bill, a cancelled original and a receivable clearing are refused with 409
 * `BILL_NOT_A_STANDING_SALE`, on create and again on issue.
 *
 * Every bill goes through the REAL bill service (`createBill` → `deleteBill`, [SeededRebookFixture]) under
 * TseMode.SIMULATION.
 *
 * On TestDb since step 5 S4j: the sales through `SeededRebookFixture` (the TestDb twin of `RebookFixture`), the
 * hand-built clearing bill a row, reads plain SQL, the archive in a temp storage directory.
 */
@Tag("testdb")
@DisplayName("Sales invoice only from a standing sale")
class SalesInvoiceStandingSaleTest {
    private lateinit var db: TestDbScope
    private val fixture by lazy { SeededRebookFixture(db.seed, "si-standing-sale-device") }

    private fun scenario(block: () -> Unit) =
        invoicingTestApp { _, scope ->
            db = scope
            block()
        }

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun service() = appSalesInvoiceService()

    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private fun issuer(): UUID = db.seed.admin(employeeNumber = "SSI_I", username = "ssi_issuer").id

    private fun stornoOf(billId: Long): Long = db.seed.stornoOf(billId)

    private fun invoicesFor(billId: Long): Long = db.sql.long("SELECT count(*) FROM sales_invoice WHERE bill_id = ?", billId)

    private fun assertMoney(
        expected: String,
        actual: BigDecimal?,
        what: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$what: expected $expected, got ${actual?.toPlainString()}")

    /** Creating from [billId] is refused with 409 BILL_NOT_A_STANDING_SALE and writes no invoice. */
    private fun assertCreateRefused(
        billId: Long,
        what: String,
    ) {
        val error = assertFailsWith<PosException>(what) { runBlocking { service().createFromBill(billId, buyer, createdBy = null) } }
        assertEquals(PosErrorCode.BILL_NOT_A_STANDING_SALE, error.code, what)
        assertEquals(HttpStatusCode.Conflict, error.httpStatus, what)
        assertEquals(0L, invoicesFor(billId), "$what: a refusal leaves no draft behind")
    }

    /**
     * A clearing is a payment receipt against an issued invoice. Built by hand: the real till path
     * ([SalesInvoiceServiceImpl.settleAtTill]) needs a receivable invoice, and all that matters here
     * is the bill's `clears_sales_invoice_id`.
     */
    private fun handBuiltClearingOf(
        originalBillId: Long,
        invoiceId: Long,
    ): Long {
        val original = db.sql.rows("SELECT employee_id, table_session FROM bill WHERE id = ?", originalBillId).single()
        val now = currentTimeStamp()
        return db.seed.billRow(
            employeeId = original["employee_id"] as UUID,
            sessionId = (original["table_session"] as Number).toLong(),
            billNumber = "RE-CLEAR-1",
            billAmount = "0",
            paidAmount = "23.00",
            startTime = now,
            endTime = now,
            extra = listOf("clears_sales_invoice_id" to db.salesInvoices.findById(invoiceId)?.id),
        )
    }

    // ------------------------------------------------------------------------------------------
    // Refused kinds
    // ------------------------------------------------------------------------------------------

    @Test
    fun `a Storno bill and the cancelled original cannot be invoiced`() =
        scenario {
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
                fixture.storno(sale)

                assertCreateRefused(stornoOf(sale.billId), "Storno bill")
                assertCreateRefused(sale.billId, "cancelled original")
            }
        }

    @Test
    fun `a receivable clearing cannot be invoiced`() =
        scenario {
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
                val invoiceId = runBlocking { service().createFromBill(sale.billId, buyer, null) }.id
                runBlocking { service().issue(invoiceId, issuer()) }

                assertCreateRefused(handBuiltClearingOf(sale.billId, invoiceId), "receivable clearing")
            }
        }

    @Test
    fun `issue re-asserts it - a draft whose bill is no longer a standing sale is refused before a number is taken`() =
        scenario {
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
                val draftId = runBlocking { service().createFromBill(sale.billId, buyer, null) }.id
                val other = fixture.closeSale(TipRecipient.EMPLOYEE)
                fixture.storno(other)
                val stornoId = stornoOf(other.billId)
                // No API repoints a draft; this stands in for any future path that could.
                db.seed.updateSalesInvoice(draftId, "bill_id" to stornoId)

                val error = assertFailsWith<PosException> { runBlocking { service().issue(draftId, issuer()) } }

                assertEquals(PosErrorCode.BILL_NOT_A_STANDING_SALE, error.code)
                run {
                    val draft = db.salesInvoices.findById(draftId)!!
                    assertEquals(SalesInvoiceStatus.DRAFT, draft.status)
                    assertNull(draft.invoiceNumber, "a refused issue consumes no number")
                }
            }
        }

    @Test
    fun `POST from-bill for a Storno bill is a 409 BILL_NOT_A_STANDING_SALE over HTTP`() =
        invoicingTestApp(setupData = { it.seed.admin() }) { client, scope ->
            db = scope
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
                fixture.storno(sale)
                val stornoId = stornoOf(sale.billId)
                val token = runBlocking { TestAuthHelper.loginAsAdmin(client) }

                val response =
                    runBlocking {
                        client.post("/api/v1/sales-invoices/from-bill") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody(
                                SalesInvoiceDto.CreateFromBillRequestDto(
                                    billId = stornoId,
                                    buyerName = "Musterfirma GmbH",
                                    buyerStreet = "Industriestr. 5",
                                    buyerZip = "10117",
                                    buyerCity = "Berlin",
                                ),
                            )
                        }
                    }

                assertEquals(HttpStatusCode.Conflict, response.status)
                val problem = testJson.decodeFromString<ProblemDetail>(runBlocking { response.bodyAsText() })
                assertEquals(PosErrorCode.BILL_NOT_A_STANDING_SALE.name, problem.code)
                assertEquals(0L, invoicesFor(stornoId))
            }
        }

    // ------------------------------------------------------------------------------------------
    // The original stays invoiceable
    // ------------------------------------------------------------------------------------------

    @Test
    fun `the original of a sale is invoiceable`() =
        scenario {
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)

                val draftId = runBlocking { service().createFromBill(sale.billId, buyer, null) }.id
                runBlocking { service().issue(draftId, issuer()) }

                run {
                    val issued = db.salesInvoices.findById(draftId)!!
                    assertEquals(SalesInvoiceStatus.ISSUED, issued.status)
                    assertMoney("23.00", issued.taxInclusiveTotal, "invoice total")
                }
            }
        }
}
