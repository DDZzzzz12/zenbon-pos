package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.invoicing.settledBillForInvoicing
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The end-to-end path: a real bill with items, VAT details and a TSE transaction becomes a draft
 * invoice, then an issued one. On TestDb since step 5 S4j (the bill is `settledBillForInvoicing`, reads are plain SQL,
 * the archive goes to a temp storage directory).
 */
@Tag("testdb")
class SalesInvoiceFromBillTest {
    /** Built per test, not as a field: the app starts Koin inside the test body, and the PDF service is resolved from it. */
    private fun service() = appSalesInvoiceService()

    private var cachedIssuer: java.util.UUID? = null

    /**
     * One employee per test, created on first use. JUnit builds a fresh instance per test method, so
     * the cache resets — and creating a second admin inside one test collides on the unique username.
     */
    private fun TestDbScope.issuer(): java.util.UUID = cachedIssuer ?: seed.admin(employeeNumber = "ISS002", username = "issuer2").id.also { cachedIssuer = it }

    private val buyer =
        InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private fun TestDbScope.billId(): Long = sql.long("SELECT min(id) FROM bill")

    private fun scenario(
        isTraining: Boolean = false,
        block: TestDbScope.() -> Unit,
    ) = invoicingTestApp(setupData = { it.seed.settledBillForInvoicing(isTraining) }) { _, db -> db.block() }

    @Test
    fun `a settled bill becomes a POS_SETTLED draft carrying the receipt reference`() =
        scenario {
            val id = billId()

            val draftId = runBlocking { service().createFromBill(id, buyer, createdBy = null) }.id

            val draft = salesInvoices.findById(draftId)!!
            assertEquals(SalesInvoiceStatus.DRAFT, draft.status)
            assertEquals(RevenueOrigin.POS_SETTLED, draft.revenueOrigin)
            assertEquals(id, draft.billId)
            assertEquals("Musterfirma GmbH", draft.buyerName)
            assertTrue(draft.notes?.contains("Beleg") == true, "the receipt reference belongs on the invoice")
            assertEquals(2, salesInvoices.lines(draftId).size)
            assertEquals(1, salesInvoices.vatBreakdown(draftId).size)
        }

    /** The columns were 10 wide while `shop_info.shop_country` is free text: "Deutschland" has 11 characters. */
    @Test
    fun `a country written out in full fits for seller and buyer`() =
        scenario {
            sql.rows("UPDATE shop_info SET shop_country = 'Deutschland' RETURNING shop_id")

            val draftId = runBlocking { service().createFromBill(billId(), buyer.copy(country = "Deutschland"), null) }.id

            assertEquals(
                listOf("Deutschland", "Deutschland"),
                sql
                    .rows("SELECT buyer_country, seller_country FROM sales_invoice WHERE id = ?", draftId)
                    .single()
                    .let { listOf(it["buyer_country"], it["seller_country"]) },
            )
        }

    @Test
    fun `a shop address longer than 255 characters fits as the seller street`() =
        scenario {
            val address = "A".repeat(500)
            sql.rows("UPDATE shop_info SET shop_address = ? RETURNING shop_id", address)

            val draftId = runBlocking { service().createFromBill(billId(), buyer, null) }.id

            assertEquals(address, sql.rows("SELECT seller_street FROM sales_invoice WHERE id = ?", draftId).single()["seller_street"])
        }

    @Test
    fun `the draft's totals equal the bill's fiscal split`() =
        scenario {
            val id = billId()
            val expectedTotal =
                sql
                    .rows("SELECT total_amount FROM bill_vat_detail WHERE bill_id = ?", id)
                    .fold(BigDecimal.ZERO) { a, r -> a + (r["total_amount"] as BigDecimal) }

            val draftId = runBlocking { service().createFromBill(id, buyer, null) }.id

            assertEquals(0, expectedTotal.compareTo(salesInvoices.findById(draftId)!!.taxInclusiveTotal))
        }

    @Test
    fun `the TSE block is snapshotted onto the invoice`() =
        scenario {
            val id = billId()
            val expected =
                sql
                    .longs(
                        "SELECT t.transaction_number FROM bill b JOIN tse_transaction t ON t.id = b.tse_transaction_id WHERE b.id = ?",
                        id,
                    ).singleOrNull()

            val draftId = runBlocking { service().createFromBill(id, buyer, null) }.id

            val draft = salesInvoices.findById(draftId)!!
            assertEquals(expected, draft.tseTransactionNumber, "§6 KassenSichV: the Beleg discloses the signature")
            assertNotNull(draft.tseSerialNumber)
            assertNotNull(draft.tseSignature)
        }

    @Test
    fun `line VAT rates land in percent units, not as the stored fraction`() =
        scenario {
            val draftId = runBlocking { service().createFromBill(billId(), buyer, null) }.id

            assertEquals(0, BigDecimal("19.00").compareTo(salesInvoices.lines(draftId).first().vatRate))
            assertEquals(0, BigDecimal("19.00").compareTo(salesInvoices.vatBreakdown(draftId).first().vatRate))
        }

    @Test
    fun `a second invoice for the same bill is refused`() =
        scenario {
            val id = billId()
            runBlocking { service().createFromBill(id, buyer, null) }

            val error = assertFailsWith<PosException> { runBlocking { service().createFromBill(id, buyer, null) } }
            assertEquals(PosErrorCode.SALES_INVOICE_BILL_ALREADY_INVOICED, error.code)
        }

    @Test
    fun `a training bill is refused`() =
        scenario(isTraining = true) {
            val error =
                assertFailsWith<PosException> { runBlocking { service().createFromBill(billId(), buyer, null) } }
            assertEquals(PosErrorCode.SALES_INVOICE_BILL_NOT_INVOICEABLE, error.code)
        }

    @Test
    fun `an unknown bill is refused`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, _ ->
            val error =
                assertFailsWith<PosException> { runBlocking { service().createFromBill(999_999L, buyer, null) } }
            assertEquals(PosErrorCode.SALES_INVOICE_BILL_NOT_INVOICEABLE, error.code)
        }

    @Test
    fun `the draft issues cleanly and comes out already paid`() =
        scenario {
            val draftId = runBlocking { service().createFromBill(billId(), buyer, null) }.id

            runBlocking { service().issue(draftId, issuer()) }

            val issued = salesInvoices.findById(draftId)!!
            assertEquals(SalesInvoiceStatus.ISSUED, issued.status)
            assertNotNull(issued.invoiceNumber)
            assertEquals(0, BigDecimal.ZERO.compareTo(issued.openAmount), "the till already took the money")
            assertEquals(0, issued.taxInclusiveTotal!!.compareTo(issued.prepaidAmount))
        }
}
