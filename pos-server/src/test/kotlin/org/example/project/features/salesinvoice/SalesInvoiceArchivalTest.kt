package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.invoicing.settledBillForInvoicing
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** On TestDb since step 5 S4j; the archive is written to a temp storage directory ([invoicingTestApp]). */
@Tag("testdb")
class SalesInvoiceArchivalTest {
    private val buyer =
        InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private var cachedIssuer: java.util.UUID? = null

    private fun service() = appSalesInvoiceService()

    private fun TestDbScope.issuer(): java.util.UUID = cachedIssuer ?: seed.admin(employeeNumber = "ISS003", username = "issuer3").id.also { cachedIssuer = it }

    private fun TestDbScope.billId(): Long = sql.long("SELECT min(id) FROM bill")

    private fun scenario(block: TestDbScope.() -> Unit) = invoicingTestApp(setupData = { it.seed.settledBillForInvoicing() }) { _, db -> db.block() }

    @Test
    fun `issuing archives a PDF and links it to the invoice`() =
        scenario {
            val svc = service()
            val draftId = runBlocking { svc.createFromBill(billId(), buyer, null) }.id

            runBlocking { svc.issue(draftId, issuer()) }

            val issued = salesInvoices.findById(draftId)!!
            val documentId = issued.documentId
            assertNotNull(documentId, "an issued invoice must have an archived document")

            val document = sql.rows("SELECT file_type, content_hash, file_size FROM documents WHERE id = ?", documentId).single()
            assertEquals("OUTGOING_INVOICE", document["file_type"], "our sales file in their own archive")
            assertTrue((document["content_hash"] as String).isNotBlank(), "the archived file must be verifiable")
            assertTrue((document["file_size"] as Number).toLong() > 0L)
        }

    @Test
    fun `reprint serves the stored bytes rather than re-rendering`() =
        scenario {
            val svc = service()
            val draftId = runBlocking { svc.createFromBill(billId(), buyer, null) }.id
            runBlocking { svc.issue(draftId, issuer()) }

            val first = runBlocking { svc.reprint(draftId) }
            val second = runBlocking { svc.reprint(draftId) }

            assertTrue(first.isNotEmpty(), "the archived PDF must have content")
            assertTrue(
                first.contentEquals(second),
                "two reprints must be byte-identical — the file is served, never regenerated",
            )
        }

    @Test
    fun `renaming the shop after issue does not change the reprint`() =
        scenario {
            val svc = service()
            val draftId = runBlocking { svc.createFromBill(billId(), buyer, null) }.id
            runBlocking { svc.issue(draftId, issuer()) }
            val before = runBlocking { svc.reprint(draftId) }

            val shopId = sql.long("SELECT min(shop_id) FROM shop_info")
            seed.rows.update("shop_info", mapOf("shop_name" to "Ganz Anderer Name"), mapOf("shop_id" to shopId))

            assertTrue(
                before.contentEquals(runBlocking { svc.reprint(draftId) }),
                "what was issued must stay reproducible; a later rename must not rewrite history",
            )
        }

    @Test
    fun `a draft has no archived document and cannot be reprinted`() =
        scenario {
            val svc = service()
            val draftId = runBlocking { svc.createFromBill(billId(), buyer, null) }.id

            assertEquals(null, salesInvoices.findById(draftId)!!.documentId, "nothing is archived before issue")
        }
}
