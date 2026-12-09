package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.deviceTerminal
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.sales.receivablePaymentType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Slice 4c-1: the receivable is decided at settlement and frozen on the payment row, the invoice's
 * origin and money split are derived from it (§7), and a bill an issued invoice describes cannot be
 * reversed behind its back (§9a).
 *
 * Bills are built through `BillService.createBill` rather than by writing rows, so the freeze is
 * exercised on the real settlement path — writing `createsReceivable` by hand would test the
 * assertion instead of the code.
 *
 * On TestDb since step 5 S4j: master data through the repositories, the terminal and the open line through the
 * production writers (`TestSeed.orderItem`), the archive in a temp storage directory.
 */
@Tag("testdb")
@DisplayName("Receivable settlement, derived origin, and the storno guard")
class BillReceivableGuardTest {
    private val deviceId = "rcv-device"

    /** Reserved bill numbers leak across tests otherwise — same reason as BillTerminalLinkTest. */
    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun invoices() = appSalesInvoiceService()

    private val buyer =
        InvoiceBuyer(name = "Catering Nord GmbH", street = "Hafenweg 3", zip = "20457", city = "Hamburg")

    private fun TestDbScope.seedTerminal() = seed.deviceTerminal(deviceId, "RCV-CLIENT")

    /** One 80.00 @19% OPEN item on a fresh session owned by [admin]; returns (itemId, sessionId). */
    private fun TestDbScope.seedOrderItem(
        admin: EmployeeRecord,
        suffix: String,
    ): Pair<Long, Long> {
        val vat19 = seed.defaultVatRates().first()
        val tws = seed.tableWithSession("RCV_$suffix", owner = admin.id)
        val category = seed.category("RCV Cat $suffix")
        val product =
            seed.createProduct(
                categoryId = category.id,
                productName = "RCV Product $suffix",
                productNumber = "RCV_$suffix",
                price = BigDecimal("80.0000"),
            )
        val itemId = seed.orderItem(tws.sessionId, product.id, "80.00", vat19)
        return itemId to tws.sessionId
    }

    private fun TestDbScope.receivableType(name: String): Long = seed.receivablePaymentType(name)

    /** Settles one 80.00 bill with the given legs and returns its id. */
    private fun TestDbScope.settle(
        admin: EmployeeRecord,
        suffix: String,
        legs: List<PaymentDto.PaymentRequest>,
    ): Long {
        val (itemId, sessionId) = seedOrderItem(admin, suffix)
        seedTerminal()
        return runBlocking {
            GlobalContext.get().get<BillService>().createBill(
                employeeId = admin.id.toString(),
                deviceId = deviceId,
                request =
                    BillDto.CreateBillRequestDto(
                        tableSessionId = sessionId,
                        orderItems = listOf(itemId),
                        billAmount = "80.00",
                        tips = "0.00",
                        payments = legs,
                    ),
            )
        }.billId
    }

    private fun issueInvoiceFor(
        billId: Long,
        issuer: EmployeeRecord,
    ): Long {
        val draftId = runBlocking { invoices().createFromBill(billId, buyer, createdBy = null) }.id
        runBlocking { invoices().issue(draftId, issuedBy = issuer.id) }
        return draftId
    }

    @Test
    fun `a fully on-account settlement makes the invoice POS_RECEIVABLE and fully open`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "RCV_A", username = "rcv_a")
            val transfer = db.receivableType("Ueberweisung_A")
            val billId = db.settle(admin, "A", listOf(PaymentDto.PaymentRequest("80.00", transfer)))

            val invoiceId = issueInvoiceFor(billId, admin)

            run {
                val invoice = db.salesInvoices.findById(invoiceId)!!
                assertEquals(RevenueOrigin.POS_RECEIVABLE, invoice.revenueOrigin)
                assertEquals(0, BigDecimal("80.00").compareTo(invoice.amountDue), "the whole total is owed")
                assertEquals(0, BigDecimal.ZERO.compareTo(invoice.prepaidAmount), "nothing was prepaid")
                assertEquals(0, BigDecimal("80.00").compareTo(invoice.openAmount), "open for the allocation engine")
                val note = invoice.notes.orEmpty()
                assertTrue(!note.contains("dankend erhalten"), "an open receivable must not be acknowledged as received: $note")
                assertTrue(note.contains("80,00 €") && note.contains("zur Zahlung fällig"), "the note must state the due amount: $note")
            }
        }

    @Test
    fun `the worked mixed tender prepays 30 and owes 50`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "RCV_B", username = "rcv_b")
            val cash = db.seed.paymentType("Bar_B", isCash = true)
            val transfer = db.receivableType("Ueberweisung_B")
            val billId =
                db.settle(
                    admin,
                    "B",
                    listOf(
                        PaymentDto.PaymentRequest("30.00", cash.id),
                        PaymentDto.PaymentRequest("50.00", transfer),
                    ),
                )

            val invoiceId = issueInvoiceFor(billId, admin)

            run {
                val invoice = db.salesInvoices.findById(invoiceId)!!
                assertEquals(RevenueOrigin.POS_RECEIVABLE, invoice.revenueOrigin)
                assertEquals(0, BigDecimal("30.00").compareTo(invoice.prepaidAmount), "the cash share is prepaid")
                assertEquals(0, BigDecimal("50.00").compareTo(invoice.amountDue), "only the receivable share is owed")
                assertEquals(
                    0,
                    invoice.taxInclusiveTotal!!.compareTo(invoice.prepaidAmount!! + invoice.amountDue!!),
                    "prepaid + due == total (BT-113 + BT-115)",
                )
                val note = invoice.notes.orEmpty()
                assertTrue(note.startsWith("Teilbetrag von 30,00 € dankend erhalten"), "only the cash share is received: $note")
                assertTrue(note.contains("offene Betrag von 50,00 €"), "the open share must be stated as due: $note")
            }
        }

    @Test
    fun `an ordinary cash settlement stays POS_SETTLED and owes nothing`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "RCV_C", username = "rcv_c")
            val cash = db.seed.paymentType("Bar_C", isCash = true)
            val billId = db.settle(admin, "C", listOf(PaymentDto.PaymentRequest("80.00", cash.id)))

            val invoiceId = issueInvoiceFor(billId, admin)

            run {
                val invoice = db.salesInvoices.findById(invoiceId)!!
                assertEquals(RevenueOrigin.POS_SETTLED, invoice.revenueOrigin)
                assertEquals(0, BigDecimal.ZERO.compareTo(invoice.openAmount), "case A opens nothing")
                assertTrue(invoice.notes.orEmpty().startsWith("Betrag dankend erhalten am "), "a paid bill keeps the thank-you note")
            }
        }

    @Test
    fun `the payment snapshot wins over a later edit of the payment type`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "RCV_D", username = "rcv_d")
            val transfer = db.receivableType("Ueberweisung_D")
            val billId = db.settle(admin, "D", listOf(PaymentDto.PaymentRequest("80.00", transfer)))

            // The shop decides tomorrow that this tender is no longer a receivable.
            db.seed.write { db.seed.repository<PaymentTypeRepository>().updatePaymentType(transfer, createsReceivable = false) }

            val draftId = runBlocking { invoices().createFromBill(billId, buyer, createdBy = null) }.id

            run {
                assertEquals(
                    RevenueOrigin.POS_RECEIVABLE,
                    db.salesInvoices.findById(draftId)!!.revenueOrigin,
                    "the frozen payment flag decides, not the type's current value",
                )
            }
        }

    @Test
    fun `a bill whose invoice is issued cannot be storno'd, and the refusal names it`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "RCV_E", username = "rcv_e")
            val transfer = db.receivableType("Ueberweisung_E")
            val billId = db.settle(admin, "E", listOf(PaymentDto.PaymentRequest("80.00", transfer)))
            val invoiceId = issueInvoiceFor(billId, admin)
            val number = db.salesInvoices.findById(invoiceId)!!.invoiceNumber

            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        GlobalContext.get().get<BillService>().deleteBill(
                            employeeId = admin.id.toString(),
                            deviceId = deviceId,
                            billId = billId.toString(),
                            deletingReason = "Versehen",
                        )
                    }
                }

            assertNotNull(number)
            assertTrue(
                error.message?.contains(number) == true,
                "the refusal must name the invoice to cancel first, was: ${error.message}",
            )
            assertNull(
                db.sql.string("SELECT deleting_reason FROM bill WHERE id = ?", billId),
                "a refused storno leaves the bill untouched",
            )
        }

    @Test
    fun `a draft invoice does not block the storno and goes with it`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val admin = db.seed.admin(employeeNumber = "RCV_F", username = "rcv_f")
            val cash = db.seed.paymentType("Bar_F", isCash = true)
            val billId = db.settle(admin, "F", listOf(PaymentDto.PaymentRequest("80.00", cash.id)))
            val draftId = runBlocking { invoices().createFromBill(billId, buyer, createdBy = null) }.id

            runBlocking {
                GlobalContext.get().get<BillService>().deleteBill(
                    employeeId = admin.id.toString(),
                    deviceId = deviceId,
                    billId = billId.toString(),
                    deletingReason = "Versehen",
                )
            }

            run {
                assertNull(db.salesInvoices.findById(draftId), "a draft consumed no number and goes with the bill")
            }
        }
}
