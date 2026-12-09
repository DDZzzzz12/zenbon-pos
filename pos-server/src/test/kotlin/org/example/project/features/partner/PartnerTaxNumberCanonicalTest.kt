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
 * `business_partner.tax_number` is the resolver's second rung and is compared with an exact `eq`,
 * so what the creditor paths store and what the debtor paths store has to be the same string for
 * the same input. It was not: `orNull` trimmed on the debtor side, the creditor side did not, and
 * the reader did not either — so a company entered through one path was invisible from the other.
 */
@Tag("testdb")
@DisplayName("Party tax number is canonicalized on every path")
class PartnerTaxNumberCanonicalTest : AccountingScopeTest() {
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }
    private val documents by lazy { fx }
    private val resolver by lazy { testSupplierAssignment(suppliers) }

    @Test
    fun `the creditor and debtor paths store one key for the same messy input`() {
        tx {
            suppliers.createSupplier(name = "Metro AG", taxNumber = " 12/345/67890 ")
            debtors.createDebtor(
                seededShopId,
                name = "Elektro Schmidt",
                taxNumber = " 12/345/67890 ",
            )
        }

        tx {
            val creditorParty =
                fx.suppliers
                    .all()
                    .first()
                    .partner
            val debtorParty =
                fx.debtors
                    .all()
                    .first()
                    .partner
            assertEquals("1234567890", creditorParty.taxNumber)
            assertEquals(creditorParty.taxNumber, debtorParty.taxNumber)
        }
    }

    @Test
    fun `an invoice's tax number reaches a party created through the debtor path`() {
        val partyId =
            tx {
                debtors
                    .createDebtor(
                        seededShopId,
                        name = "Getränke Müller GmbH",
                        taxNumber = "12/345/67890",
                    ).partnerId
            }

        tx {
            // The unslashed spelling of the same Steuernummer, padded the way an XML text node
            // hands it over. It is one number, so it must find the one company that has it.
            val invoice =
                documents.createInvoice(
                    sellerName = "Mueller Getraenke",
                    sellerTaxNumber = " 1234567890 ",
                )
            resolver.assign(repository<InvoiceRecordRepository>().findById(invoice.id)!!)

            val resolvedParty = linkedSupplier(invoice)?.partner
            assertEquals(partyId, resolvedParty?.id)
            assertEquals(
                1,
                fx.partners
                    .all()
                    .count()
                    .toInt(),
                "the company already existed; a second one would split its ledger in two",
            )
        }
    }
}
