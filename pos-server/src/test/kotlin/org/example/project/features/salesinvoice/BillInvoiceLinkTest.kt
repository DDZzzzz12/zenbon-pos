package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.settledBillForInvoicing
import org.example.project.testutils.seed.sales.billResponse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The till disables its invoice action from these two fields, so a bill that already carries a live
 * invoice must say so on the wire rather than only refusing at `from-bill` with a 409.
 *
 * On TestDb since step 5 S4j: the bill's response is read with `TestSeed.billResponse` (the record read the bill
 * routes build), the archive goes to a temp storage directory.
 */
@Tag("testdb")
class BillInvoiceLinkTest {
    private fun service() = appSalesInvoiceService()

    private var cachedIssuer: java.util.UUID? = null

    private fun TestDbScope.issuer(): java.util.UUID =
        cachedIssuer ?: seed.admin(employeeNumber = "LNK001", username = "linkissuer").id.also { cachedIssuer = it }

    private val buyer =
        InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private fun TestDbScope.billId(): Long = sql.long("SELECT min(id) FROM bill")

    private fun scenario(block: TestDbScope.() -> Unit) = invoicingTestApp(setupData = { it.seed.settledBillForInvoicing() }) { _, db -> db.block() }

    @Test
    fun `a bill with no invoice reports none, and an issued one reports its number`() =
        scenario {
            val id = billId()

            assertNull(seed.billResponse(id).salesInvoiceId, "no invoice yet")
            assertNull(seed.billResponse(id).salesInvoiceNumber, "no number yet")

            val draftId = runBlocking { service().createFromBill(id, buyer, createdBy = null) }.id
            val issued = runBlocking { service().issue(draftId, issuedBy = issuer()) }
            val issuedNumber = issued.invoiceNumber

            val dto = seed.billResponse(id)
            assertEquals(draftId, dto.salesInvoiceId)
            assertNotNull(issuedNumber, "issuing consumes a number")
            assertEquals(issuedNumber, dto.salesInvoiceNumber)
        }

    @Test
    fun `a cancelled invoice frees the bill's slot again`() =
        scenario {
            val id = billId()

            val draftId = runBlocking { service().createFromBill(id, buyer, createdBy = null) }.id
            runBlocking { service().issue(draftId, issuedBy = issuer()) }
            runBlocking { service().cancel(draftId, cancelledBy = issuer(), reason = "Tippfehler") }

            assertNull(
                seed.billResponse(id).salesInvoiceId,
                "cancelling frees the bill's slot so a corrected invoice can be issued",
            )
        }
}
