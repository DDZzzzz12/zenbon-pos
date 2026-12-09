package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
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
import kotlin.test.assertNull

/**
 * The origin guard: the standalone editor must not be able to rewrite a bill-snapshotted draft, and
 * an issued invoice must still agree with the bill it claims to render.
 *
 * On TestDb since step 5 S4j: the direct `replaceDraftContent` goes through [TestDbSalesInvoices] (the production
 * record repository), reads are plain SQL, the archive goes to a temp storage directory.
 */
@Tag("testdb")
class SalesInvoiceOriginGuardTest {
    private lateinit var db: TestDbScope

    private fun service() = appSalesInvoiceService()

    private var cachedIssuer: java.util.UUID? = null

    private fun issuer(): java.util.UUID =
        cachedIssuer ?: db.seed
            .admin(employeeNumber = "OG001", username = "originguard")
            .id
            .also { cachedIssuer = it }

    private fun scenario(block: () -> Unit) =
        invoicingTestApp(setupData = { it.seed.settledBillForInvoicing() }) { _, scope ->
            db = scope
            block()
        }

    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private fun updateRequest() =
        SalesInvoiceDto.UpdateStandaloneRequestDto(
            buyerName = "Umgeschrieben GmbH",
            serviceDate = "2026-08-17T10:00:00",
            lines =
                listOf(
                    SalesInvoiceDto.StandaloneLineInputDto(
                        itemName = "Erfundene Position",
                        quantity = "1",
                        grossUnitPrice = "9999.00",
                        vatRate = "19.00",
                    ),
                ),
        )

    @Test
    fun `editing a POS_SETTLED draft through the standalone editor is refused and leaves it unchanged`() {
        scenario {
            val billId = db.sql.long("SELECT min(id) FROM bill")
            val draft = runBlocking { service().createFromBill(billId, buyer, createdBy = issuer()) }
            val originalTotal = draft.totals.taxInclusiveTotal
            val originalLine =
                db.salesInvoices
                    .lines(draft.id)
                    .first()
                    .itemName

            val error =
                assertFailsWith<PosException> {
                    runBlocking { service().updateStandaloneAsDto(draft.id, updateRequest()) }
                }
            assertEquals(PosErrorCode.SALES_INVOICE_ORIGIN_MISMATCH, error.code)

            val after = db.salesInvoices.findById(draft.id)!!
            assertEquals(SalesInvoiceStatus.DRAFT, after.status)
            assertEquals(0, originalTotal!!.compareTo(after.taxInclusiveTotal), "the bill-snapshotted total must survive")
            assertEquals(
                originalLine,
                db.salesInvoices
                    .lines(draft.id)
                    .first()
                    .itemName,
                "the bill-snapshotted lines must survive",
            )
            assertEquals("Musterfirma GmbH", after.buyerName, "the buyer block must survive")
        }
    }

    @Test
    fun `a POS_SETTLED draft whose totals no longer match its bill cannot be issued`() {
        scenario {
            val billId = db.sql.long("SELECT min(id) FROM bill")
            val draft = runBlocking { service().createFromBill(billId, buyer, createdBy = issuer()) }

            // The realistic attack: a future editor with only a status guard calls
            // `replaceDraftContent` directly (bypassing the origin check), rewriting lines AND
            // totals consistently — so the content validator passes and only the bill re-assertion
            // can catch it.
            val invoice = db.seed.read { db.seed.repository<SalesInvoiceRecordRepository>().findById(draft.id)!! }
            TestDbSalesInvoices(db).replaceDraftContent(invoice, rewrittenContent())

            val error =
                assertFailsWith<PosException> {
                    runBlocking { service().issue(draft.id, issuedBy = issuer()) }
                }
            assertEquals(PosErrorCode.SALES_INVOICE_AMOUNT_MISMATCH, error.code)

            val after = db.salesInvoices.findById(draft.id)!!
            assertNull(after.invoiceNumber, "a rejected issuance must consume no number")
            assertEquals(SalesInvoiceStatus.DRAFT, after.status)
        }
    }

    /** A self-consistent draft content whose total has nothing to do with the bill's 28.30. */
    private fun rewrittenContent(): org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent {
        val net = BigDecimal("999.0000")
        val vat = BigDecimal("189.8100")
        val gross = net.add(vat)
        val line =
            org.example.project.features.salesinvoice.domain.service.StandaloneLineContent(
                itemName = "Erfundene Position",
                itemDescription = null,
                quantity = BigDecimal.ONE,
                unitCode = "C62",
                grossUnitPrice = gross,
                netUnitPrice = net,
                lineNetAmount = net,
                vatRate = BigDecimal("19.00"),
                vatCategoryCode = "S",
                vatAmount = vat,
                lineGrossAmount = gross,
            )
        return org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent(
            buyerName = "Umgeschrieben GmbH",
            buyerVatId = null,
            buyerStreet = null,
            buyerZip = null,
            buyerCity = null,
            buyerCountry = null,
            buyerEmail = null,
            serviceDate = kotlinx.datetime.LocalDateTime(2026, 8, 17, 10, 0),
            dueDate = null,
            paymentTermsText = null,
            notes = null,
            lines = listOf(line),
            vatRows =
                listOf(
                    org.example.project.features.salesinvoice.domain.service.StandaloneVatRowContent(
                        vatRatePercent = BigDecimal("19.00"),
                        vatCategoryCode = "S",
                        taxableAmount = net,
                        vatAmount = vat,
                    ),
                ),
            lineNetTotal = net,
            taxTotal = vat,
            taxInclusiveTotal = gross,
        )
    }

    @Test
    fun `a POS_SETTLED draft still issues when its totals agree with the bill`() {
        scenario {
            val billId = db.sql.long("SELECT min(id) FROM bill")
            val draft = runBlocking { service().createFromBill(billId, buyer, createdBy = issuer()) }

            runBlocking { service().issue(draft.id, issuedBy = issuer()) }

            val after = db.salesInvoices.findById(draft.id)!!
            assertEquals(SalesInvoiceStatus.ISSUED, after.status)
        }
    }
}
