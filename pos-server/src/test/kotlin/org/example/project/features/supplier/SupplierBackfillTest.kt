package org.example.project.features.supplier

import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.supplier.data.service.SupplierBackfill
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class SupplierBackfillTest : AccountingScopeTest() {
    private val documents by lazy { fx }
    private val suppliers by lazy { repository<SupplierRepository>() }

    private fun backfill() = SupplierBackfill(repository<InvoiceRecordRepository>(), testSupplierAssignment(suppliers))

    @Test
    fun `existing invoices gain a creditor`() {
        // The assertion runs in a second transaction on purpose: read back inside the writing
        // one, the former Exposed identity map served the entity it already held, so the test would pass
        // even if the FK column never reached the database.
        val invoiceId =
            tx {
                val invoice = documents.createInvoice(sellerName = "Metro AG", sellerVatId = "DE123456789")
                assertEquals(1, backfill().run().linked)
                invoice.id
            }

        tx {
            val linkedParty =
                repository<InvoiceRecordRepository>()
                    .findById(invoiceId)!!
                    .supplierId
                    ?.let { fx.suppliers.findById(it) }
                    ?.partner
            assertEquals("Metro AG", linkedParty?.name)
        }
    }

    @Test
    fun `two invoices from one VAT id collapse to one creditor`() {
        tx {
            documents.createInvoice(sellerName = "Metro AG", sellerVatId = "DE123456789")
            documents.createInvoice(sellerName = "METRO Deutschland", sellerVatId = "DE123456789")
            backfill().run()

            assertEquals(1, fx.suppliers.all().count())
        }
    }

    @Test
    fun `running twice links nothing new`() {
        tx {
            documents.createInvoice(sellerName = "Metro AG", sellerVatId = "DE123456789")
            backfill().run()
            val second = backfill().run()

            assertEquals(0, second.linked)
            assertEquals(1, second.skippedAlreadyLinked)
            assertEquals(1, fx.suppliers.all().count())
        }
    }

    @Test
    fun `an invoice with no seller name is skipped, not linked to an empty creditor`() {
        tx {
            val invoice = documents.createInvoice()
            val report = backfill().run()

            assertNull(repository<InvoiceRecordRepository>().findById(invoice.id)!!.supplierId)
            assertEquals(1, report.skippedNoSeller)
            assertEquals(0, fx.suppliers.all().count())
        }
    }
}
