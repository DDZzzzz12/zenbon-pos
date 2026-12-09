package org.example.project.features.partner

import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.supplier.data.service.normalizeSupplierName
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The party's `normalized_name` is computed **one** way, no matter which role created the party.
 *
 * The resolver looks a company up with `normalizedName eq normalizeSupplierName(sellerName)`. A
 * party written with a different key is invisible to that lookup, and the resolver then creates a
 * second party for a company we already have — silently, in the exact case the business-partner
 * model exists for: an invoice arriving from a firm we already sell to.
 */
@Tag("testdb")
@DisplayName("Party normalized name is creditor-normalized on every path")
class PartnerNormalizedNameTest : AccountingScopeTest() {
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }

    @Test
    fun `a debtor-created party is findable by the key the resolver computes`() {
        tx {
            debtors.createDebtor(seededShopId, name = "Metro AG")
        }

        // Reloaded in its own transaction: the in-memory entity would prove only that a field
        // was assigned, not that the row a lookup reads carries the key.
        tx {
            val party =
                fx.debtors
                    .all()
                    .first()
                    .partner
            assertEquals(
                normalizeSupplierName("Metro AG"),
                party.normalizedName,
                "the resolver searches for this key; a debtor-created party must carry it",
            )
        }
    }

    @Test
    fun `the creditor and debtor paths produce the same key for the same company`() {
        tx {
            suppliers.createSupplier(name = "Metro AG")
            debtors.createDebtor(seededShopId, name = "Metro AG")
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
            assertEquals(
                creditorParty.normalizedName,
                debtorParty.normalizedName,
                "one company, one comparison key — whichever role happened to create the party",
            )
        }
    }
}
