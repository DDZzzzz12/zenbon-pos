package org.example.project.features.bank

import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class BankAccountRepositoryTest : AccountingScopeTest() {
    private val repo by lazy { repository<BankAccountRepository>() }

    @Test
    fun `findByIban normalises spacing and case`() {
        tx {
            repo.create(NewBankAccount(shopId, "DE89370400440532013000", null, "Commerzbank", null, null))

            assertEquals("DE89370400440532013000", repo.findByIban("de89 3704 0044 0532 0130 00")?.iban)
            assertNull(repo.findByIban("DE00000000000000000000"))
            assertNull(repo.findByIban(null))
            assertNull(repo.findByIban("   "))
        }
    }

    @Test
    fun `create stores the IBAN in canonical form`() {
        tx {
            val account = repo.create(NewBankAccount(shopId, "de89 3704 0044 0532 0130 00", null, null, null, null))
            assertEquals("DE89370400440532013000", account.iban)
        }
    }

    @Test
    fun `listActive excludes deactivated accounts`() {
        tx {
            repo.create(NewBankAccount(shopId, "DE89370400440532013000", null, null, null, null))
            repo.create(NewBankAccount(shopId, "DE02120300000000202051", null, null, null, null))
        }
        seed.rows.update("bank_account", set = mapOf("is_active" to false), where = mapOf("iban" to "DE02120300000000202051"))
        tx {
            assertEquals(listOf("DE89370400440532013000"), repo.listActive().map { it.iban })
        }
    }
}
