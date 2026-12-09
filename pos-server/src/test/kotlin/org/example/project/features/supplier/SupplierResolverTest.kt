package org.example.project.features.supplier

import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("testdb")
class SupplierResolverTest : AccountingScopeTest() {
    private val documents by lazy { fx }
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val resolver by lazy { testSupplierAssignment(suppliers) }

    @Test
    fun `an unmatched VAT id auto-creates a confirmed supplier`() {
        tx {
            val invoice =
                documents.createInvoice(sellerName = "Metro AG", sellerVatId = "DE123456789")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            val supplier = linkedSupplier(invoice)!!
            assertEquals("Metro AG", supplier.partner.name)
            assertEquals("DE123456789", supplier.partner.vatId)
            assertFalse(supplier.isProvisional)
        }
    }

    @Test
    fun `a matching VAT id reuses the existing supplier despite a different spelling`() {
        tx {
            val existing = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val invoice =
                documents.createInvoice(sellerName = "METRO Deutschland", sellerVatId = "DE123456789")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(existing.id, linkedSupplier(invoice)?.id)
            // The existing master-data name is NOT overwritten by the invoice's spelling.
            assertEquals("Metro AG", linkedSupplier(invoice)?.partner?.name)
        }
    }

    @Test
    fun `no VAT id but an exact normalized name links instead of creating`() {
        tx {
            val existing = suppliers.createSupplier(name = "Getränke Müller GmbH", vatId = "DE111111111")
            val invoice = documents.createInvoice(sellerName = "getränke müller")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(existing.id, linkedSupplier(invoice)?.id)
        }
    }

    @Test
    fun `no VAT id and no match creates a provisional supplier`() {
        tx {
            val invoice = documents.createInvoice(sellerName = "Kleiner Handwerksbetrieb")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertTrue(linkedSupplier(invoice)!!.isProvisional)
        }
    }

    @Test
    fun `a known IBAN resolves the supplier when name and VAT id are absent`() {
        tx {
            val existing = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            suppliers.registerBankAccount(existing.partnerId, "DE89370400440532013000", null, null)

            val invoice = documents.createInvoice(paymentIban = "DE89370400440532013000")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(existing.id, linkedSupplier(invoice)?.id)
        }
    }

    @Test
    fun `an invoice with no identifying data at all is left unlinked`() {
        tx {
            val invoice = documents.createInvoice()
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)
            assertNull(linkedSupplier(invoice))
        }
    }

    @Test
    fun `the invoice IBAN joins the supplier's known set`() {
        tx {
            val invoice =
                documents.createInvoice(
                    sellerName = "Metro AG",
                    sellerVatId = "DE123456789",
                    paymentIban = "DE89370400440532013000",
                )
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertTrue(
                suppliers.knowsIban(
                    linkedSupplier(invoice)!!
                        .partner.id,
                    "DE89370400440532013000",
                ),
            )
        }
    }

    @Test
    fun `an IBAN the supplier has never used is reported as unknown`() {
        tx {
            val existing = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            suppliers.registerBankAccount(existing.partnerId, "DE89370400440532013000", null, null)

            val invoice =
                documents.createInvoice(
                    sellerName = "Metro AG",
                    sellerVatId = "DE123456789",
                    paymentIban = "DE00111122223333444455",
                )
            val outcome = resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertTrue(outcome.ibanWasUnknown)
        }
    }

    @Test
    fun `an IBAN the supplier already uses is not reported as unknown`() {
        tx {
            val existing = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            suppliers.registerBankAccount(existing.partnerId, "DE89370400440532013000", null, null)

            val invoice =
                documents.createInvoice(
                    sellerName = "Metro AG",
                    sellerVatId = "DE123456789",
                    paymentIban = "DE89370400440532013000",
                )
            assertFalse(resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!).ibanWasUnknown)
        }
    }

    @Test
    fun `a newly created supplier's first IBAN is not reported as unknown`() {
        tx {
            val invoice =
                documents.createInvoice(
                    sellerName = "Neue Firma",
                    sellerVatId = "DE555555555",
                    paymentIban = "DE89370400440532013000",
                )
            assertFalse(resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!).ibanWasUnknown)
        }
    }

    @Test
    fun `the VAT id rung outranks the name rung`() {
        tx {
            val byVatId = suppliers.createSupplier(name = "Alpha Handel", vatId = "DE123456789")
            val byName = suppliers.createSupplier(name = "Beta Vertrieb", vatId = null)

            // Points at Alpha by VAT id and at Beta by name. VAT id must win.
            val invoice =
                documents.createInvoice(sellerName = "Beta Vertrieb", sellerVatId = "DE123456789")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(byVatId.id, linkedSupplier(invoice)?.id)
            assertNotEquals(byName.id, linkedSupplier(invoice)?.id)
        }
    }

    @Test
    fun `the IBAN rung outranks the name rung`() {
        tx {
            val byIban = suppliers.createSupplier(name = "Gamma Logistik", vatId = "DE222222222")
            suppliers.registerBankAccount(byIban.partnerId, "DE89370400440532013000", null, null)
            val byName = suppliers.createSupplier(name = "Delta Service", vatId = null)

            val invoice =
                documents.createInvoice(
                    sellerName = "Delta Service",
                    paymentIban = "DE89370400440532013000",
                )
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(byIban.id, linkedSupplier(invoice)?.id)
            assertNotEquals(byName.id, linkedSupplier(invoice)?.id)
        }
    }

    @Test
    fun `an invoice that already carries a supplier is not re-linked`() {
        tx {
            val hand = suppliers.createSupplier(name = "Von Hand zugeordnet", vatId = null)
            // Every rung would point somewhere else: the VAT id matches another creditor.
            val other = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val invoice =
                documents.createInvoice(sellerName = "Metro AG", sellerVatId = "DE123456789")
            fx.invoices.update(invoice.id) { supplierId = supplierEntity(hand).id }

            val outcome = resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(hand.id, linkedSupplier(invoice)?.id)
            assertNotEquals(other.id, linkedSupplier(invoice)?.id)
            assertEquals(hand.id, outcome.supplier?.id)
            assertFalse(outcome.created)
        }
    }

    @Test
    fun `created distinguishes a new supplier from a reused one`() {
        tx {
            val fresh = documents.createInvoice(sellerName = "Erste GmbH", sellerVatId = "DE777777777")
            assertTrue(resolver.assign(repository<InvoiceRecordRepository>().findById(fresh.id)!!).created)

            val second = documents.createInvoice(sellerName = "Erste GmbH", sellerVatId = "DE777777777")
            assertFalse(resolver.assign(repository<InvoiceRecordRepository>().findById(second.id)!!).created)
        }
    }
}
