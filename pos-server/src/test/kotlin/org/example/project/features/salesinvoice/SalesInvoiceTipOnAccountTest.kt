package org.example.project.features.salesinvoice

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.sales.SeededRebookFixture.SaleSpec
import org.example.project.testutils.seed.sales.SeededRebookFixture.Tender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The Ausgangsrechnung covers the meal, never the tip. A tip booked "auf Rechnung" is money the guest
 * owes that the invoice cannot ask for, so the invoice is refused with 409
 * `SALES_INVOICE_TIP_ON_ACCOUNT` — on create and on issue — rather than silently capping the open
 * amount at the meal (which `ReceivableSettlement.split` used to do). The operator rebooks the tip to
 * cash or card first.
 *
 * On TestDb since step 5 S4j: the sale through `SeededRebookFixture` (the TestDb twin of `RebookFixture`), reads are
 * plain SQL, the archive goes to a temp storage directory.
 */
@Tag("testdb")
@DisplayName("Sales invoice refused when the tip was paid on account")
class SalesInvoiceTipOnAccountTest {
    private lateinit var db: TestDbScope
    private val fixture by lazy { SeededRebookFixture(db.seed, "si-tip-on-account-device") }

    private fun scenario(block: () -> Unit) =
        invoicingTestApp { _, scope ->
            db = scope
            block()
        }

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun service() = appSalesInvoiceService()

    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private fun issuer(): UUID = db.seed.admin(employeeNumber = "STA_I", username = "sta_issuer").id

    private fun invoicesFor(billId: Long): Long = db.sql.long("SELECT count(*) FROM sales_invoice WHERE bill_id = ?", billId)

    private fun assertMoney(
        expected: String,
        actual: BigDecimal?,
        what: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$what: expected $expected, got ${actual?.toPlainString()}")

    private fun assertCreateRefused(billId: Long) {
        val error = assertFailsWith<PosException> { runBlocking { service().createFromBill(billId, buyer, createdBy = null) } }
        assertEquals(PosErrorCode.SALES_INVOICE_TIP_ON_ACCOUNT, error.code, error.message)
        assertEquals(HttpStatusCode.Conflict, error.httpStatus)
        assertEquals(0L, invoicesFor(billId), "a refusal leaves no draft behind")
    }

    private fun invoiceAndIssue(billId: Long): Long {
        val draftId = runBlocking { service().createFromBill(billId, buyer, createdBy = null) }.id
        runBlocking { service().issue(draftId, issuer()) }
        return draftId
    }

    /** A Zahlartwechsel of a 23.00 card sale to [payments] with a 2.00 tip — the only way to split a tender. */
    private fun rebookedWith(
        recipient: TipRecipient,
        vararg payments: Pair<String, (SeededRebookFixture.Sale) -> Long>,
    ): Long {
        val sale = fixture.closeSale(recipient)
        return fixture
            .rebook(
                sale,
                BillDto.RebookRequestDto(
                    payments = payments.map { (amount, type) -> PaymentDto.PaymentRequest(amount = amount, paymentTypeId = type(sale)) },
                    tips = "2.00",
                ),
            ).billId
    }

    @Test
    fun `an owner tip paid on account is refused`() =
        scenario {
            fixture.withSimulationTse {
                val sale = fixture.closeSale(SaleSpec(recipient = TipRecipient.OWNER, tender = Tender.RECEIVABLE, originalTip = "2.00"))
                assertCreateRefused(sale.billId)
            }
        }

    @Test
    fun `an employee tip paid on account is refused`() =
        scenario {
            fixture.withSimulationTse {
                val sale = fixture.closeSale(SaleSpec(recipient = TipRecipient.EMPLOYEE, tender = Tender.RECEIVABLE, originalTip = "2.00"))
                assertCreateRefused(sale.billId)
            }
        }

    @Test
    fun `the meal on account and the tip in cash is invoiced with the meal open`() =
        scenario {
            fixture.withSimulationTse {
                val billId = rebookedWith(TipRecipient.OWNER, "23.00" to { it.receivableTypeId }, "2.00" to { it.cashTypeId })

                val id = invoiceAndIssue(billId)

                run {
                    val invoice = db.salesInvoices.findById(id)!!
                    assertEquals(SalesInvoiceStatus.ISSUED, invoice.status)
                    assertEquals(RevenueOrigin.POS_RECEIVABLE, invoice.revenueOrigin)
                    assertMoney("23.00", invoice.taxInclusiveTotal, "the meal")
                    assertMoney("23.00", invoice.openAmount, "the receivable is the meal")
                    assertMoney("0.00", invoice.prepaidAmount, "nothing of the meal was prepaid")
                }
            }
        }

    @Test
    fun `a mixed tender whose receivable is within the meal is invoiced`() =
        scenario {
            fixture.withSimulationTse {
                val billId = rebookedWith(TipRecipient.EMPLOYEE, "10.00" to { it.receivableTypeId }, "15.00" to { it.cardTypeId })

                val id = invoiceAndIssue(billId)

                run {
                    val invoice = db.salesInvoices.findById(id)!!
                    assertMoney("23.00", invoice.taxInclusiveTotal, "the meal")
                    assertMoney("10.00", invoice.openAmount, "only the receivable is open")
                    assertMoney("13.00", invoice.prepaidAmount, "the card leg paid the rest of the meal")
                }
            }
        }

    @Test
    fun `issue re-asserts it - a draft whose tip went on account afterwards is refused before a number is taken`() =
        scenario {
            fixture.withSimulationTse {
                val billId = rebookedWith(TipRecipient.OWNER, "23.00" to { it.receivableTypeId }, "2.00" to { it.cashTypeId })
                val draftId = runBlocking { service().createFromBill(billId, buyer, null) }.id
                // Stands in for any path that could move the cash leg onto the account after the draft.
                db.seed.rows.update("payment", mapOf("creates_receivable" to true), mapOf("bill_id" to billId))

                val error = assertFailsWith<PosException> { runBlocking { service().issue(draftId, issuer()) } }

                assertEquals(PosErrorCode.SALES_INVOICE_TIP_ON_ACCOUNT, error.code)
                run { assertEquals(null, db.salesInvoices.findById(draftId)!!.invoiceNumber, "no number consumed") }
            }
        }
}
