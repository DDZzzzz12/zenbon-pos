package org.example.project.features.salesinvoice

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.completeDraftSalesInvoice
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.invoicing.updateSalesInvoice
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The service opens its own transaction, so these tests never call it from inside one — fixtures are written first
 * (each its own transaction), the service is called outside, and assertions read the rows back with plain SQL.
 * On TestDb since step 5 S4j; the archive goes to a temp storage directory ([invoicingTestApp]).
 */
@Tag("testdb")
class SalesInvoiceServiceTest {
    private lateinit var db: TestDbScope

    /** Built per test, not as a field: the app starts Koin inside the test body, and the PDF service is resolved from it. */
    private fun service() = appSalesInvoiceService()

    /** Issuing archives a document, and a document names the employee who issued it. */
    private var cachedIssuer: java.util.UUID? = null

    /**
     * One employee per test, created on first use. JUnit builds a fresh instance per test method, so
     * the cache resets — and creating a second admin inside one test collides on the unique username.
     */
    private fun issuer(): java.util.UUID =
        cachedIssuer ?: db.seed
            .admin(employeeNumber = "ISS001", username = "issuer")
            .id
            .also { cachedIssuer = it }

    /** A draft with one consistent line and matching totals — the shape `issue()` accepts. */
    private fun createCompleteDraft(origin: RevenueOrigin = RevenueOrigin.STANDALONE): Long = db.seed.completeDraftSalesInvoice(origin)

    private fun scenario(block: () -> Unit) =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, scope ->
            db = scope
            block()
        }

    @Test
    fun `issue stamps a number from the configured range`() {
        scenario {
            val id = createCompleteDraft()

            runBlocking { service().issue(id, issuer()) }

            run {
                val issued = db.salesInvoices.findById(id)!!
                assertEquals(SalesInvoiceStatus.ISSUED, issued.status)
                assertTrue(
                    issued.invoiceNumber?.startsWith("RG-") == true,
                    "expected the default RG range, got ${issued.invoiceNumber}",
                )
            }
        }
    }

    @Test
    fun `a draft that fails validation consumes no number`() {
        scenario {
            val id = createCompleteDraft()
            // The lines no longer sum to the stated total.
            db.seed.updateSalesInvoice(id, "tax_inclusive_total" to BigDecimal("999.0000"))

            val error = assertFailsWith<PosException> { runBlocking { service().issue(id, issuer()) } }
            assertEquals(PosErrorCode.SALES_INVOICE_NOT_ISSUABLE, error.code)

            run {
                assertNull(db.salesInvoices.findById(id)!!.invoiceNumber, "no number may be stamped on a rejected invoice")
                assertEquals(
                    0L,
                    db.sql.long("SELECT count(*) FROM ar_number_sequence"),
                    "the counter row must not even exist — validation runs before the sequence is touched",
                )
            }
        }
    }

    @Test
    fun `cancel issues a 381 that points back at the original`() {
        scenario {
            val id = createCompleteDraft()
            runBlocking { service().issue(id, issuer()) }

            val stornoId = runBlocking { service().cancel(id, cancelledBy = issuer(), reason = "Tippfehler") }.id

            run {
                val original = db.salesInvoices.findById(id)!!
                val storno = db.salesInvoices.findById(stornoId)!!

                assertEquals("381", storno.invoiceTypeCode)
                assertEquals(original.id, storno.precedingSalesInvoiceId)
                assertEquals(SalesInvoiceStatus.CANCELLED, original.status)
                assertEquals(SalesInvoiceStatus.ISSUED, storno.status, "the Gutschrift is itself an issued document")
                assertNotNull(storno.invoiceNumber, "the Gutschrift carries its own number")
                assertEquals(
                    0,
                    BigDecimal("-37.8900").compareTo(storno.taxInclusiveTotal),
                    "a Gutschrift carries negated amounts",
                )
                assertEquals(
                    0,
                    BigDecimal.ZERO.compareTo(original.openAmount),
                    "cancelling closes the original's residual",
                )
            }
        }
    }

    @Test
    fun `the Gutschrift names the original's issuer, not today's shop data`() {
        scenario {
            val id = createCompleteDraft()
            db.seed.updateSalesInvoice(
                id,
                "seller_name" to "Zum Goldenen Hirschen GmbH",
                "seller_vat_id" to "DE123456789",
                "seller_tax_number" to "12/345/67890",
                "seller_street" to "Hauptstr. 1",
                "seller_zip" to "10115",
                "seller_city" to "Berlin",
                "seller_country" to "DE",
            )
            runBlocking { service().issue(id, issuer()) }
            // The shop is renamed after issue: the credit note reverses the ORIGINAL document.
            db.seed.rows.update(
                "shop_info",
                mapOf("company_name" to "Neuer Name GmbH"),
                mapOf("shop_id" to db.sql.long("SELECT min(shop_id) FROM shop_info")),
            )

            val stornoId = runBlocking { service().cancel(id, cancelledBy = issuer(), reason = "Kunde hat storniert") }.id

            run {
                val storno = db.salesInvoices.findById(stornoId)!!
                assertEquals("Zum Goldenen Hirschen GmbH", storno.sellerName)
                assertEquals("DE123456789", storno.sellerVatId)
                assertEquals("12/345/67890", storno.sellerTaxNumber)
                assertEquals("Hauptstr. 1", storno.sellerStreet)
                assertEquals("10115", storno.sellerZip)
                assertEquals("Berlin", storno.sellerCity)
                assertEquals("DE", storno.sellerCountry)
            }
            val text =
                org.apache.pdfbox.Loader
                    .loadPDF(runBlocking { service().reprint(stornoId) })
                    .use {
                        org.apache.pdfbox.text
                            .PDFTextStripper()
                            .getText(it)
                    }
            assertTrue(text.contains("Zum Goldenen Hirschen GmbH"), "§14 Abs. 4 Nr. 1: the issuer's name must be on the Gutschrift:\n$text")
            assertTrue(text.contains("DE123456789"), "§14 Abs. 4 Nr. 2: the issuer's USt-IdNr must be on the Gutschrift")
        }
    }

    private fun pdfText(invoiceId: Long): String =
        org.apache.pdfbox.Loader
            .loadPDF(runBlocking { service().reprint(invoiceId) })
            .use {
                org.apache.pdfbox.text
                    .PDFTextStripper()
                    .getText(it)
            }

    @Test
    fun `a Gutschrift of a signed till invoice prints the original's TSE block, never an Ausfall`() {
        scenario {
            val id = createCompleteDraft(origin = RevenueOrigin.POS_SETTLED)
            db.seed.updateSalesInvoice(
                id,
                "tse_serial_number" to "TSE-SN-4711",
                "tse_transaction_number" to 42L,
                "tse_signature_counter" to 99L,
                "tse_signature" to "c2lnbmF0dXJl",
                "tse_start_timestamp" to 1_777_942_923L,
                "tse_timestamp" to 1_777_942_924L,
                // The frozen Anhang I payload — the only source of the till's ClientID.
                "tse_qr_code_payload" to
                    "V0;TERM-GS;Kassenbeleg-V1;Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar;42;99;" +
                    "2026-05-05T01:02:03.000Z;2026-05-05T01:02:04.000Z;ecdsa-plain-SHA384;unixTime;c2lnbmF0dXJl;cHVi",
            )
            runBlocking { service().issue(id, issuer()) }

            val stornoId = runBlocking { service().cancel(id, cancelledBy = issuer(), reason = "Storno") }.id

            run {
                val storno = db.salesInvoices.findById(stornoId)!!
                assertEquals("TSE-SN-4711", storno.tseSerialNumber)
                assertEquals(42L, storno.tseTransactionNumber)
                assertEquals(99L, storno.tseSignatureCounter)
                assertEquals("c2lnbmF0dXJl", storno.tseSignature)
                assertEquals(db.salesInvoices.findById(id)!!.tseQrCodePayload, storno.tseQrCodePayload)
            }
            val original = pdfText(id)
            val storno = pdfText(stornoId)
            assertTrue(storno.contains("GUTSCHRIFT", ignoreCase = true), "the credit note is titled as one:\n$storno")
            assertTrue(!storno.contains("Ausfall"), "a signed sale must not be disclosed as a TSE outage:\n$storno")
            for (fragment in listOf(
                "TSE-Seriennr.: TSE-SN-4711",
                "TSE-Transaktion: 42",
                "Signaturzähler: 99",
                "Start (UTC): 2026-05-05T01:02:03.000Z",
                "Ende (UTC): 2026-05-05T01:02:04.000Z",
                "Kassen-Seriennr.: TERM-GS",
                "Signatur: c2lnbmF0dXJl",
            )) {
                assertTrue(original.contains(fragment), "the original prints '$fragment':\n$original")
                assertTrue(storno.contains(fragment), "the Gutschrift mirrors '$fragment':\n$storno")
            }
        }
    }

    @Test
    fun `a Gutschrift of a STANDALONE invoice prints no TSE block, like its original`() {
        scenario {
            val id = createCompleteDraft(origin = RevenueOrigin.STANDALONE)
            runBlocking { service().issue(id, issuer()) }

            val stornoId = runBlocking { service().cancel(id, cancelledBy = issuer(), reason = "Storno") }.id

            val storno = pdfText(stornoId)
            assertTrue(!storno.contains("TSE"), "a standalone invoice never touched the till:\n$storno")
            assertTrue(!pdfText(id).contains("TSE"), "and neither does its original")
        }
    }

    @Test
    fun `cancelling a draft is refused`() {
        scenario {
            val id = createCompleteDraft()

            val error = assertFailsWith<PosException> { runBlocking { service().cancel(id, issuer(), "Tippfehler") } }
            assertEquals(PosErrorCode.SALES_INVOICE_NOT_CANCELLABLE, error.code)
        }
    }

    // FO-65: the reason is printed on the Gutschrift, so it is mandatory and at most 60 characters
    // (the incoming-invoice cancellation's bound). A refusal leaves the invoice ISSUED.
    @Test
    fun `cancelling without a usable reason is refused and leaves the invoice issued`() {
        scenario {
            val id = createCompleteDraft()
            runBlocking { service().issue(id, issuer()) }

            for (bad in listOf(null, "", "   ", "x".repeat(61))) {
                val error = assertFailsWith<PosException> { runBlocking { service().cancel(id, issuer(), bad) } }
                assertEquals(PosErrorCode.VALIDATION_FAILED, error.code, "reason=$bad")
                assertEquals(HttpStatusCode.BadRequest, error.httpStatus, "reason=$bad")
            }
            run { assertEquals(SalesInvoiceStatus.ISSUED, db.salesInvoices.findById(id)!!.status) }
        }
    }

    @Test
    fun `a 60 character reason is accepted and stored trimmed`() {
        scenario {
            val id = createCompleteDraft()
            runBlocking { service().issue(id, issuer()) }
            val reason = "y".repeat(60)

            val stornoId = runBlocking { service().cancel(id, issuer(), "  $reason  ") }.id

            run { assertEquals(reason, db.salesInvoices.findById(stornoId)!!.notes) }
        }
    }

    @Test
    fun `a POS_SETTLED invoice is issued already paid and never open`() {
        scenario {
            val id = createCompleteDraft(origin = RevenueOrigin.POS_SETTLED)

            runBlocking { service().issue(id, issuer()) }

            run {
                val issued = db.salesInvoices.findById(id)!!
                assertEquals(0, BigDecimal("37.8900").compareTo(issued.prepaidAmount))
                assertEquals(0, BigDecimal.ZERO.compareTo(issued.amountDue))
                assertEquals(0, BigDecimal.ZERO.compareTo(issued.openAmount))
            }
        }
    }

    @Test
    fun `a STANDALONE invoice is issued fully open`() {
        scenario {
            val id = createCompleteDraft()

            runBlocking { service().issue(id, issuer()) }

            run {
                val issued = db.salesInvoices.findById(id)!!
                assertEquals(0, BigDecimal("37.8900").compareTo(issued.openAmount))
                assertEquals(0, BigDecimal("37.8900").compareTo(issued.amountDue))
            }
        }
    }
}
