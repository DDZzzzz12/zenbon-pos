package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceServiceImpl
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimalOrNull
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins what the bill side reads from a bill's sales invoice, through the public [BillService] only,
 * so the same assertions hold whichever way the lookup is wired: no / DRAFT / ISSUED / CANCELLED
 * invoice against `isRebookable`, `isDeletable` and the `salesInvoice*` wire fields; the Storno
 * deleting a DRAFT and refusing an ISSUED invoice; and the clears-invoice relation link.
 */
@Tag("testdb")
@DisplayName("Bill / sales-invoice lookups (characterisation)")
class BillInvoiceLookupCharacterisationTest {
    private val deviceId = "inv-lookup-device"
    private val fixtureDeviceId = deviceId
    private lateinit var db: TestDbScope
    private lateinit var fixture: SeededRebookFixture
    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    @AfterEach
    fun tearDown() {
        BillNumberTracker.clearAll()
    }

    private fun billService(): BillService = GlobalContext.get().get()

    private fun engine(): DatabaseEngine = GlobalContext.get().get()

    private fun invoiceService() =
        SalesInvoiceServiceImpl(
            numbers = ArNumberSequenceRepositoryImpl(engine()),
            billFacts = GlobalContext.get().get(),
            configManager = GlobalContext.get().get(),
            allocationWriter = GlobalContext.get().get(),
            dbErrors = engine().errors,
            writeLock = engine().writeLock,
            invoices = GlobalContext.get().get(),
            debtors = GlobalContext.get().get(),
            shops = GlobalContext.get().get(),
            documents = GlobalContext.get().get(),
            tx = GlobalContext.get().get(),
            archiver = GlobalContext.get().get(),
            auditor = GlobalContext.get().get(),
            terminals = GlobalContext.get().get(),
            employees = GlobalContext.get().get(),
            clearingBills = GlobalContext.get().get(),
        )

    private var seq = 0

    private fun issuer(): java.util.UUID {
        val n = ++seq
        return db.seed.admin(employeeNumber = "LK_I$n", username = "lk_issuer$n").id
    }

    private fun draftFor(billId: Long): Long = runBlocking { invoiceService().createFromBill(billId, buyer, createdBy = null) }.id

    private fun issue(invoiceId: Long) {
        runBlocking { invoiceService().issue(invoiceId, issuer()) }
    }

    private fun cancel(invoiceId: Long) {
        runBlocking { invoiceService().cancel(invoiceId, cancelledBy = issuer(), reason = "Tippfehler") }
    }

    private fun wire(billId: Long): BillDto.BillResponseDto = runBlocking { billService().getBillById(billId.toString()) }

    private fun invoiceCount(billId: Long): Long = db.sql.long("SELECT count(*) FROM sales_invoice WHERE bill_id = ?", billId)

    private fun openAmountOf(invoiceId: Long): BigDecimal? =
        db.sql
            .rows("SELECT open_amount FROM sales_invoice WHERE id = ?", invoiceId)
            .single()
            .decimalOrNull("open_amount")

    private fun deletingReasonOf(billId: Long): String? = db.sql.string("SELECT deleting_reason FROM bill WHERE id = ?", billId)

    private fun assertNoInvoiceFields(dto: BillDto.BillResponseDto) {
        assertNull(dto.salesInvoiceId)
        assertNull(dto.salesInvoiceNumber)
        assertNull(dto.salesInvoiceOpenAmount)
    }

    @Test
    fun `no invoice - rebookable and deletable, no invoice fields`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val dto = wire(sale.billId)
            assertTrue(dto.isRebookable)
            assertTrue(dto.isDeletable)
            assertNoInvoiceFields(dto)
        }

    @Test
    fun `DRAFT invoice - still rebookable and deletable, id reported, no number`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftFor(sale.billId)
            val dto = wire(sale.billId)
            assertTrue(dto.isRebookable)
            assertTrue(dto.isDeletable)
            assertEquals(invoiceId, dto.salesInvoiceId)
            assertNull(dto.salesInvoiceNumber, "a draft consumed no number")
            val open = openAmountOf(invoiceId)
            assertEquals(
                open?.let {
                    org.example.project.utils.formatter
                        .formatDecimal(it)
                },
                dto.salesInvoiceOpenAmount,
            )
        }

    @Test
    fun `ISSUED invoice - neither rebookable nor deletable, number and open amount reported`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftFor(sale.billId)
            issue(invoiceId)
            val number = db.sql.string("SELECT invoice_number FROM sales_invoice WHERE id = ?", invoiceId)
            val open = openAmountOf(invoiceId)
            val dto = wire(sale.billId)
            assertFalse(dto.isRebookable)
            assertFalse(dto.isDeletable)
            assertEquals(invoiceId, dto.salesInvoiceId)
            assertNotNull(number)
            assertEquals(number, dto.salesInvoiceNumber)
            assertNotNull(open, "an issued invoice carries an open amount")
            assertEquals(0, open.compareTo(BigDecimal(dto.salesInvoiceOpenAmount!!)))
            assertEquals(
                org.example.project.utils.formatter
                    .formatDecimal(open),
                dto.salesInvoiceOpenAmount,
            )
        }

    @Test
    fun `CANCELLED invoice - the bill's slot is free again`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftFor(sale.billId)
            issue(invoiceId)
            cancel(invoiceId)
            val dto = wire(sale.billId)
            assertTrue(dto.isRebookable)
            assertTrue(dto.isDeletable)
            assertNoInvoiceFields(dto)
        }

    @Test
    fun `storno deletes a DRAFT invoice with the bill`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            draftFor(sale.billId)
            assertEquals(1L, invoiceCount(sale.billId))
            fixture.storno(sale)
            assertEquals(0L, invoiceCount(sale.billId), "the draft goes with the Storno")
            assertNotNull(deletingReasonOf(sale.billId))
        }

    @Test
    fun `storno refuses an ISSUED invoice with the same code and message`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftFor(sale.billId)
            issue(invoiceId)
            val (number, billNumber) =
                db.sql.string("SELECT invoice_number FROM sales_invoice WHERE id = ?", invoiceId) to
                    db.sql.string("SELECT bill_number FROM bill WHERE id = ?", sale.billId)
            val error = assertFailsWith<PosException> { fixture.storno(sale) }
            assertEquals(PosErrorCode.SALES_INVOICE_IMMUTABLE, error.code)
            assertEquals(HttpStatusCode.Conflict, error.httpStatus)
            assertEquals(
                "Cannot delete bill $billNumber: invoice $number was issued for it. " +
                    "Cancel that invoice first — an issued invoice is only left through a 381 Gutschrift.",
                error.message,
            )
            assertEquals(1L, invoiceCount(sale.billId), "the issued invoice is untouched")
            assertEquals(null, deletingReasonOf(sale.billId))
        }

    @Test
    fun `a bill that clears an invoice links back to the bill behind that invoice`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val invoiced = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftFor(invoiced.billId)
            val clearing = fixture.closeSale(TipRecipient.EMPLOYEE)
            db.seed.rows.update("bill", mapOf("clears_sales_invoice_id" to invoiceId), mapOf("id" to clearing.billId))

            val invoicedNumber = db.sql.string("SELECT bill_number FROM bill WHERE id = ?", invoiced.billId)!!
            assertEquals(BillDto.BillLinkDto(invoiced.billId, invoicedNumber), wire(clearing.billId).relations.clearsBill)
            assertNull(wire(invoiced.billId).relations.clearsBill)
        }
}
