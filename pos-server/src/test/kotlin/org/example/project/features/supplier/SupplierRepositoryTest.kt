package org.example.project.features.supplier

import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("testdb")
class SupplierRepositoryTest : AccountingScopeTest() {
    private val repo by lazy { repository<SupplierRepository>() }

    @Test
    fun `create stores the normalized name`() {
        tx {
            val supplier = repo.createSupplier(name = "Getränke Müller GmbH", vatId = "DE111111111")
            assertEquals("getränke müller", supplier.party.normalizedName)
        }
    }

    @Test
    fun `findByVatId matches exactly`() {
        tx {
            repo.createSupplier(name = "Metro AG", vatId = "DE123456789")
            assertEquals("Metro AG", repo.findByVatId("DE123456789")?.party?.name)
            assertNull(repo.findByVatId("DE999999999"))
        }
    }

    @Test
    fun `registerBankAccount is idempotent per supplier and iban`() {
        tx {
            val supplier = repo.createSupplier(name = "Metro AG", vatId = "DE123456789")
            repo.registerBankAccount(supplier.partnerId, "DE89370400440532013000", bic = null, invoiceId = 1L)
            repo.registerBankAccount(supplier.partnerId, "DE89370400440532013000", bic = null, invoiceId = 2L)
            assertEquals(1, repo.bankAccountsFor(listOf(supplier.partnerId)).getValue(supplier.partnerId).count())
        }
    }

    @Test
    fun `knowsIban distinguishes a supplier's own accounts from another's`() {
        tx {
            val metro = repo.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val other = repo.createSupplier(name = "Andere GmbH", vatId = "DE222222222")
            repo.registerBankAccount(metro.partnerId, "DE89370400440532013000", bic = null, invoiceId = null)
            assertTrue(repo.knowsIban(metro.partnerId, "DE89370400440532013000"))
            assertTrue(!repo.knowsIban(other.partnerId, "DE89370400440532013000"))
        }
    }
}
