package org.example.project.features.debtor

import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.deactivate
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("testdb")
class DebtorRepositoryTest : AccountingScopeTest() {
    private val repo by lazy { repository<DebtorRepository>() }

    @Test
    fun `create trims blanks to null rather than storing empty strings`() {
        tx {
            val debtor = repo.createDebtor(shopId, name = "Musterfirma GmbH", vatId = "   ", city = "")

            assertNull(debtor.party.vatId, "a blank VAT id is absent, not empty")
            assertNull(debtor.party.city)
        }
    }

    @Test
    fun `findByVatId ignores spacing and case`() {
        tx {
            repo.createDebtor(shopId, name = "Musterfirma GmbH", vatId = "DE123456789")

            assertEquals("Musterfirma GmbH", repo.findByVatId("de 123 456 789")?.party?.name)
            assertNull(repo.findByVatId("DE999999999"))
            assertNull(repo.findByVatId(null))
        }
    }

    @Test
    fun `findByDebtorNo finds an assigned account and nothing for an unassigned one`() {
        tx {
            repo.createDebtor(shopId, name = "Mit Konto", debtorNo = "10247")
            repo.createDebtor(shopId, name = "Ohne Konto")

            assertEquals("Mit Konto", repo.findByDebtorNo("10247")?.party?.name)
            assertNull(repo.findByDebtorNo(null))
        }
    }

    @Test
    fun `listActive excludes deactivated debtors and sorts by name`() {
        tx {
            repo.createDebtor(shopId, name = "Zeta GmbH")
            repo.createDebtor(shopId, name = "Alpha GmbH")
            repo.deactivate(repo.createDebtor(shopId, name = "Geschlossen GmbH"))

            assertEquals(listOf("Alpha GmbH", "Zeta GmbH"), repo.listActive().map { it.party.name })
        }
    }

    @Test
    fun `debtorNoIsTaken reports an assigned account so a generator never reuses it`() {
        tx {
            repo.createDebtor(shopId, name = "Mit Konto", debtorNo = "10247")

            assertTrue(repo.debtorNoIsTaken("10247"))
            assertFalse(repo.debtorNoIsTaken("10248"))
        }
    }
}
