package org.example.project.features.partner

import org.example.project.db.DatabaseEngine
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which parties are probably the same company.
 *
 * A suggestion, never an action: the spec is explicit that deciding two accounting identities are
 * one company must not be made by a `WHERE vat_id =` clause. This only gathers the candidates.
 */
@Tag("testdb")
@DisplayName("Duplicate suggestions")
class PartnerDuplicateSuggestionTest : AccountingScopeTest() {
    private val partners by lazy { BusinessPartnerRepositoryImpl(repository<DatabaseEngine>(), ::currentTimeStamp) }
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }

    @Test
    fun `a creditor and a debtor sharing a VAT id are suggested as one group`() {
        tx {
            suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            debtors.createDebtor(seededShopId, name = "Metro AG", vatId = "DE123456789")
        }

        tx {
            val groups = partners.findDuplicateGroups(limit = 50)

            assertEquals(1, groups.size, "one company, seen twice, is one group")
            assertEquals(2, groups.single().partners.size)
            assertEquals("DE123456789", groups.single().key)
        }
    }

    /**
     * The name rung matters more than the VAT one in practice: a hand-captured creditor often has no
     * VAT id at all, which is exactly when a duplicate goes unnoticed.
     */
    @Test
    fun `parties sharing a normalized name are suggested even with no VAT id`() {
        tx {
            suppliers.createSupplier(name = "Getränke-Müller GmbH")
            debtors.createDebtor(seededShopId, name = "Getränke Müller")
        }

        tx {
            val groups = partners.findDuplicateGroups(limit = 50)

            assertEquals(1, groups.size, "the normalizer folds the hyphen and the legal form")
            assertEquals(2, groups.single().partners.size)
        }
    }

    /** Two genuinely different companies must not be offered. */
    @Test
    fun `unrelated parties are not suggested`() {
        tx {
            suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            suppliers.createSupplier(name = "Bäckerei Schmidt", vatId = "DE999999999")
        }

        tx {
            assertTrue(partners.findDuplicateGroups(limit = 50).isEmpty())
        }
    }
}
