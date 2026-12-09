package org.example.project.features.bank

import org.example.project.features.bank.data.service.StatementAccountResolver
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.statementRow
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class StatementAccountResolverTest : AccountingScopeTest(withShop = false) {
    private val accounts by lazy { repository<BankAccountRepository>() }

    private fun resolver() = StatementAccountResolver(accounts, repository())

    /** Stands in for what `:accounting-banking` writes on upload: a statement with an IBAN and no account. */
    private fun statement(iban: String?): Long = seed.statementRow(accountIban = iban)

    private fun bankAccountOf(statementId: Long): Long? = tx { repository<BankStatementRecordRepository>().findById(statementId)?.bankAccountId }

    @Test
    fun `a statement whose IBAN is known gets the account`() {
        val shopId = seed.shop().shopId
        val account = tx { accounts.create(NewBankAccount(shopId, "DE89370400440532013000", null, "Commerzbank", null, null)) }
        val stmt = statement("DE89 3704 0044 0532 0130 00")

        val report = tx { resolver().resolveUnassigned() }

        assertEquals(1, report.resolved)
        assertEquals(account.id, bankAccountOf(stmt))
    }

    @Test
    fun `an unknown IBAN is reported, not invented as an account`() {
        val stmt = statement("DE00111122223333444455")

        val report = tx { resolver().resolveUnassigned() }

        assertEquals(0, report.resolved)
        assertEquals(listOf("DE00111122223333444455"), report.unknownIbans)
        assertNull(bankAccountOf(stmt))
        assertEquals(0, tx { accounts.countAll() })
    }

    @Test
    fun `a statement with no IBAN at all is counted separately`() {
        statement(null)

        val report = tx { resolver().resolveUnassigned() }

        assertEquals(0, report.resolved)
        assertEquals(1, report.withoutIban)
        assertEquals(emptyList(), report.unknownIbans)
    }

    @Test
    fun `an already-assigned statement is left alone`() {
        val shopId = seed.shop().shopId
        val first = tx { accounts.create(NewBankAccount(shopId, "DE89370400440532013000", null, null, null, null)) }
        tx { accounts.create(NewBankAccount(shopId, "DE02120300000000202051", null, null, null, null)) }
        val stmt = seed.statementRow(accountIban = "DE02120300000000202051", bankAccountId = first.id)

        tx { resolver().resolveUnassigned() }

        // Still the hand-assigned account, not the one its IBAN points at.
        assertEquals(first.id, bankAccountOf(stmt))
        assertEquals(2, tx { accounts.countAll() })
    }
}
