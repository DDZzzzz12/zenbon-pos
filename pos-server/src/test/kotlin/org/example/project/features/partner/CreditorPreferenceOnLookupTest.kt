package org.example.project.features.partner

import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * An invoice must never mint a *second* creditor for a company that already has one.
 *
 * Two parties may legitimately carry the same VAT id — a creditor and a debtor are deliberately not
 * merged automatically (see `PartnerPerRoleTest`) — so the party lookup can face a choice. The
 * choice is not free: picking the party *without* a creditor role makes the resolver attach a new
 * one, and there is then a second creditor for one VAT id, created by a path that never consults
 * the `SUPPLIER_VAT_ID_TAKEN` guard. The dropped unique index on `supplier.vat_id` used to catch
 * that; the lookup's preference for an existing creditor role is what catches it now.
 *
 * The debtor's party is created **first** on purpose, so it holds the lower id: an undirected
 * `firstOrNull()` picks it, which is exactly the wrong answer.
 */
@Tag("testdb")
@DisplayName("Party lookup prefers the party that already trades as a creditor")
class CreditorPreferenceOnLookupTest : AccountingScopeTest() {
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }
    private val documents by lazy { fx }
    private val resolver by lazy { testSupplierAssignment(suppliers) }

    @Test
    fun `an invoice reaches the existing creditor rather than the debtor's party`() {
        val creditorId =
            tx {
                // First, so it wins any id-ordered tie: a company we sell to, no creditor role.
                debtors.createDebtor(
                    seededShopId,
                    name = "Metro AG",
                    vatId = "DE123456789",
                )
                // Second: the creditor an operator captured for the same VAT id.
                suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789").id
            }

        tx {
            val invoice =
                documents.createInvoice(sellerName = "Metro AG", sellerVatId = "DE123456789")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(
                creditorId,
                linkedSupplier(invoice)?.id,
                "the invoice must attach to the creditor that already exists",
            )
            assertEquals(
                1,
                fx.suppliers
                    .all()
                    .count()
                    .toInt(),
                "resolving an invoice must not create a second creditor for one VAT id",
            )
        }
    }

    @Test
    fun `the same holds when only the tax number identifies the seller`() {
        val creditorId =
            tx {
                debtors.createDebtor(
                    seededShopId,
                    name = "Getränke Müller GmbH",
                    taxNumber = "12/345/67890",
                )
                suppliers.createSupplier(name = "Getränke Müller GmbH", taxNumber = "12/345/67890").id
            }

        tx {
            val invoice =
                documents.createInvoice(
                    sellerName = "Getränke Müller GmbH",
                    sellerTaxNumber = "12/345/67890",
                )
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(creditorId, linkedSupplier(invoice)?.id)
            assertEquals(
                1,
                fx.suppliers
                    .all()
                    .count()
                    .toInt(),
            )
        }
    }

    @Test
    fun `and when only the name matches, which has no uniqueness at all`() {
        val creditorId =
            tx {
                debtors.createDebtor(
                    seededShopId,
                    name = "Metro AG",
                )
                suppliers.createSupplier(name = "Metro AG").id
            }

        tx {
            val invoice = documents.createInvoice(sellerName = "metro")
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            assertEquals(creditorId, linkedSupplier(invoice)?.id)
            assertEquals(
                1,
                fx.suppliers
                    .all()
                    .count()
                    .toInt(),
            )
        }
    }
}
