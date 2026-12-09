package org.example.project.features.supplier

import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class InvoiceSupplierLinkTest : AccountingScopeTest() {
    private val repo by lazy { fx }

    @Test
    fun `an invoice starts unlinked and can be pointed at a supplier`() {
        // Written and read in separate transactions on purpose: inside the writing one the former Exposed
        // identity map returned the entity it already held, so the assertion would hold even if
        // the FK column never reached the database.
        val (invoiceId, supplierId) =
            tx {
                val invoice = repo.createInvoice(sellerName = "Metro AG")
                assertNull(invoice.supplierId)

                // `partner_id` is non-null, so the role row needs a party even where the
                // party is not what the test is about.
                val party =
                    fx.partners.insert {
                        this.shopId = seededShopId
                        this.name = "Metro AG"
                    }
                val supplier =
                    fx.suppliers.insert {
                        this.partnerId = party.id
                    }
                fx.invoices.update(invoice.id) { supplierId = supplier.id }
                invoice.id to supplier.id
            }

        tx {
            val reloaded = fx.invoices.findById(invoiceId)!!
            assertEquals(supplierId, reloaded.supplierId)
            // The asserted snapshot is untouched by the link.
            assertEquals("Metro AG", reloaded.sellerName)
        }
    }
}
