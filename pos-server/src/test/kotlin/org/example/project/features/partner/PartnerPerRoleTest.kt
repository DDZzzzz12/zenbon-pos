package org.example.project.features.partner

import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Every role row has a party, and the party carries the identity.
 *
 * Creating a creditor and a debtor that share a VAT id produces **two** parties, deliberately.
 * Deciding that two accounting identities are one company is a human judgement with fiscal reach —
 * it belongs in the merge feature (stage 3), not in a create path guessing from a VAT id.
 */
@Tag("testdb")
@DisplayName("One party per role")
class PartnerPerRoleTest : AccountingScopeTest() {
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }

    @Test
    fun `a supplier and a debtor sharing a VAT id get two parties, not one`() {
        // Both go through their repositories rather than `Entity.new`: `partner_id` is non-null
        // as of the previous task, so a bare `fx.debtors.insert { }` cannot satisfy the schema — and
        // routing through the repository is what this test is actually about.
        tx {
            suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            debtors.createDebtor(
                seededShopId,
                name = "Metro AG",
                vatId = "DE123456789",
            )
        }

        tx {
            val supplierParty =
                fx.suppliers
                    .all()
                    .first()
                    .partner
            val debtorParty =
                fx.debtors
                    .all()
                    .first()
                    .partner
            assertEquals("Metro AG", supplierParty.name)
            assertEquals("Metro AG", debtorParty.name)
            assertEquals(
                2,
                listOf(supplierParty.id, debtorParty.id).distinct().size,
                "nothing may merge them automatically — that is a human decision",
            )
        }
    }
}
