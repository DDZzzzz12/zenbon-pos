package org.example.project.features.supplier

import kotlinx.datetime.LocalDate
import org.example.project.einvoice.model.EInvoice
import org.example.project.einvoice.model.EInvoiceFormat
import org.example.project.einvoice.model.EInvoiceParty
import org.example.project.features.document.data.service.ParsedInvoiceWriter
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.data.service.InvoiceSupplierAssignment
import org.example.project.features.supplier.data.service.SupplierResolver
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The parse path must leave every invoice linked to a creditor.
 *
 * Goes through [ParsedInvoiceWriter.write] and [ParsedInvoiceWriter.linkSupplier] rather than calling the resolver directly — the point of
 * this task is the *wiring*, so a test that bypassed the writer would pass whether or not the
 * wiring exists.
 *
 * Each assertion runs in its own transaction, following [ParsedInvoiceWriter]'s own test: inside one
 * transaction the former Exposed identity map could serve back the entity just written rather than what the
 * columns actually stored.
 */
@Tag("testdb")
class ParsedInvoiceSupplierTest : AccountingScopeTest() {
    private val invoices by lazy { repository<InvoiceRecordRepository>() }
    private val writer by lazy {
        ParsedInvoiceWriter(
            invoices,
            InvoiceSupplierAssignment(SupplierResolver(repository<SupplierRepository>(), repository<BusinessPartnerRepository>()), invoices),
        )
    }

    /** The parse path's two steps, each in its own transaction, as the upload runs them. */
    private fun writeAndLink(invoice: EInvoice): Long {
        val invoiceId = tx { writer.write(invoice, sourceDocumentId = null) }
        tx { writer.linkSupplier(invoiceId) }
        return invoiceId
    }

    private fun parsed(
        invoiceNumber: String,
        vatId: String? = "DE123456789",
        iban: String? = null,
    ) = EInvoice(
        format = EInvoiceFormat.FACTUR_X,
        invoiceNumber = invoiceNumber,
        issueDate = LocalDate(2026, 3, 4),
        currency = "EUR",
        seller =
            EInvoiceParty(
                name = "Metro AG",
                vatId = vatId,
                street = "Metro-Straße 1",
                zip = "40235",
                city = "Düsseldorf",
                country = "DE",
            ),
        vatBreakdown = emptyList(),
        paymentIban = iban,
    )

    @Test
    fun `writing a parsed invoice links a supplier`() {
        val invoiceId = writeAndLink(parsed("RE-1"))

        tx {
            val stored = fx.invoices.findById(invoiceId)!!
            val supplier = stored.supplierId?.let { fx.suppliers.findById(it) }
            assertNotNull(supplier, "the parse path must resolve a creditor")
            assertEquals("Metro AG", supplier?.partner?.name)
            assertEquals("DE123456789", supplier?.partner?.vatId)
            assertEquals(1, fx.suppliers.all().count())
        }
    }

    @Test
    fun `a second invoice from the same VAT id does not create a second supplier`() {
        writeAndLink(parsed("RE-1"))
        writeAndLink(parsed("RE-2"))

        tx { assertEquals(1, fx.suppliers.all().count()) }
    }

    @Test
    fun `the parsed payment IBAN joins the supplier's known set`() {
        val invoiceId = writeAndLink(parsed("RE-1", iban = "DE89370400440532013000"))

        tx {
            val supplier = fx.suppliers.findById(fx.invoices.findById(invoiceId)!!.supplierId!!)!!
            val ibans = fx.rowsOf("supplier_bank_account", "partner_id" to supplier.partner.id).map { it["iban"] }
            assertEquals(listOf("DE89370400440532013000"), ibans)
        }
    }
}
