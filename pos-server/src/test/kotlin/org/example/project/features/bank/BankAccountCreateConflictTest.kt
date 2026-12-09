package org.example.project.features.bank

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bank.BankAccountDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bank.data.service.BankAccountServiceImpl
import org.example.project.features.bank.data.service.StatementAccountResolver
import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.bank.domain.repository.DuplicateBankAccountIbanException
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `BankAccountServiceImpl.create` answers 409 `BANK_ACCOUNT_IBAN_TAKEN` for the repository's duplicate-IBAN
 * signal **only**. The check before the insert is not atomic with it, so a concurrent create losing on the
 * unique index is the one failure the 409 exists for; any other [IllegalStateException] (a failed re-read
 * of the inserted row, a driver error) is a defect and must not be reported as "this IBAN is taken".
 */
@Tag("testdb")
class BankAccountCreateConflictTest : AccountingScopeTest() {
    private val typedIban = "de89 3704 0044 0532 0130 00"

    private fun service(failure: Throwable) =
        BankAccountServiceImpl(
            FailingCreate(failure),
            StatementAccountResolver(FailingCreate(failure), repository()),
            repository(),
            repository(),
            repository(),
        )

    private fun request() = BankAccountDto.CreateRequestDto(iban = typedIban)

    @Test
    fun `an unrelated IllegalStateException from the repository is not a 409`() {
        val boom = IllegalStateException("boom")

        val thrown = assertFailsWith<Throwable> { runBlocking { service(boom).create(request()) } }

        assertTrue(
            thrown !is PosException || thrown.code != PosErrorCode.BANK_ACCOUNT_IBAN_TAKEN,
            "a non-duplicate failure must not be answered with BANK_ACCOUNT_IBAN_TAKEN: $thrown",
        )
    }

    @Test
    fun `a duplicate IBAN lost on the unique index is a 409 naming the canonical IBAN and keeping the cause`() {
        val duplicate = DuplicateBankAccountIbanException(RuntimeException("unique violation"))

        val thrown = assertFailsWith<PosException> { runBlocking { service(duplicate).create(request()) } }

        assertEquals(PosErrorCode.BANK_ACCOUNT_IBAN_TAKEN, thrown.code)
        assertEquals(HttpStatusCode.Conflict, thrown.httpStatus)
        assertEquals("A bank account with IBAN DE89370400440532013000 already exists", thrown.message)
        assertSame(duplicate, thrown.cause)
    }

    /** Finds nothing, so the pre-check passes, and fails the insert with [failure]. */
    private class FailingCreate(
        private val failure: Throwable,
    ) : BankAccountRepository {
        override fun create(account: NewBankAccount): BankAccountRecord = throw failure

        override fun findById(id: Long): BankAccountRecord? = null

        override fun findByIban(iban: String?): BankAccountRecord? = null

        override fun listActive(): List<BankAccountRecord> = emptyList()

        override fun countAll(): Long = 0
    }
}
