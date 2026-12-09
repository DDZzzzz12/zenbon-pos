package org.example.project.features.bank

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.features.bank.data.service.BankAccountServiceImpl
import org.example.project.features.bank.data.service.StatementAccountResolver
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.statementRow
import org.example.project.testutils.seed.accounting.transactionRow
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * `GET /api/bank-accounts/{id}/statements/{statementId}/transactions` — the bookings behind a
 * statement, which Bankkonten names by count and now lets an operator open.
 */
@Tag("testdb")
@DisplayName("Statement transactions")
class StatementTransactionsTest : AccountingScopeTest() {
    private val accounts by lazy { repository<BankAccountRepository>() }
    private val service by lazy {
        BankAccountServiceImpl(
            accounts,
            StatementAccountResolver(accounts, repository()),
            repository(),
            repository(),
            repository(),
        )
    }

    /** An own account of the shop (`BankAccountRepository.create`); its id. */
    private fun account(iban: String): Long =
        tx {
            accounts
                .create(NewBankAccount(shopId = shopId, iban = iban, bic = null, bankName = "Commerzbank", accountHolder = null, ledgerAccount = null))
                .id
        }

    private fun statement(accountId: Long?): Long =
        seed.statementRow(
            accountIban = null,
            bankAccountId = accountId,
            "statement_date" to LocalDateTime(2027, 3, 31, 0, 0),
            "period_start" to LocalDateTime(2027, 3, 1, 0, 0),
            "period_end" to LocalDateTime(2027, 3, 31, 0, 0),
            "created_at" to LocalDateTime(2027, 3, 31, 0, 0),
        )

    private fun booking(
        statementId: Long,
        day: Int,
        amount: String,
        open: String? = null,
        direction: String = "DEBIT",
        counterparty: String? = null,
        remittance: String? = null,
    ): Long =
        seed.transactionRow(
            statementId,
            BigDecimal(amount),
            "booking_date" to LocalDateTime(2027, 3, day, 0, 0),
            "value_date" to LocalDateTime(2027, 3, day, 0, 0),
            "open_amount" to open?.let { BigDecimal(it) },
            "credit_debit" to direction,
            "counterparty_name" to counterparty,
            "remittance_unstructured" to remittance,
        )

    @Test
    fun `bookings come back oldest first, with what each one still owes`() {
        val accountId = account("DE89370400440532013000")
        val statementId =
            run {
                val stmt = statement(accountId)
                booking(stmt, day = 18, amount = "70.0000", counterparty = "Beitragsservice")
                booking(stmt, day = 4, amount = "220.0000", open = "20.0000", counterparty = "Lieferant Mai GmbH")
                stmt
            }

        val page = runBlocking { service.statementTransactions(accountId, statementId, limit = 100, offset = 0) }

        assertEquals(listOf("Lieferant Mai GmbH", "Beitragsservice"), page.items.map { it.counterpartyName })
        assertEquals(2, page.total)
        // 220,00 with 20,00 left; 70,00 with nothing computed, so the whole amount is still open.
        assertEquals(listOf("20.00", "70.00"), page.items.map { it.openAmount })
        assertEquals(listOf("220.00", "70.00"), page.items.map { it.amount })
    }

    /**
     * The residual falls back to the full amount, the same rule the Zuordnung queue applies.
     *
     * `open_amount` is NULL on every booking `:accounting-banking` parses — nothing writes it at ingest — so
     * reading the column alone would render every freshly imported statement as fully settled. That
     * is the same defect the creditor list carried against invoices.
     */
    @Test
    fun `a booking with no residual written is fully open, not settled`() {
        val accountId = account("DE89370400440532013000")
        val statementId =
            run {
                val stmt = statement(accountId)
                booking(stmt, day = 2, amount = "349.9900")
                stmt
            }

        val page = runBlocking { service.statementTransactions(accountId, statementId, limit = 100, offset = 0) }

        assertEquals("349.99", page.items.single().openAmount)
    }

    /**
     * The account in the path is a guard, not decoration.
     *
     * Without it anyone holding `CREDITOR_READ` reads any account's bookings by guessing a statement
     * id. It answers 404 rather than 403, because saying "forbidden" would confirm the id is real.
     */
    @Test
    fun `a statement belonging to another account is a 404`() {
        val (mineId, theirStatementId) =
            run {
                val mine = account("DE89370400440532013000")
                val theirs = account("DE02120300000000202051")
                val stmt = statement(theirs)
                booking(stmt, day = 5, amount = "10.0000")
                mine to stmt
            }

        assertFailsWith<PosException> {
            runBlocking { service.statementTransactions(mineId, theirStatementId, limit = 100, offset = 0) }
        }
        Unit
    }

    /** An unassigned statement belongs to no account, so no account may read it either. */
    @Test
    fun `a statement no account claims is a 404`() {
        val (accountId, orphanId) =
            run {
                val acc = account("DE89370400440532013000")
                acc to statement(accountId = null)
            }

        assertFailsWith<PosException> {
            runBlocking { service.statementTransactions(accountId, orphanId, limit = 100, offset = 0) }
        }
        Unit
    }

    /**
     * Paging walks the statement once.
     *
     * The value-date order needs the id tiebreak to be stable: these five bookings deliberately share
     * two dates, so an engine left to its own ordering could repeat or skip one across the boundary.
     */
    @Test
    fun `paging returns each booking exactly once and keeps the total whole`() {
        val accountId = account("DE89370400440532013000")
        val statementId =
            run {
                val stmt = statement(accountId)
                listOf(1, 1, 2, 2, 3).forEachIndexed { index, day ->
                    booking(stmt, day = day, amount = "10.0000", counterparty = "Zahlung $index")
                }
                stmt
            }

        val first = runBlocking { service.statementTransactions(accountId, statementId, limit = 2, offset = 0) }
        val second = runBlocking { service.statementTransactions(accountId, statementId, limit = 2, offset = 2) }
        val third = runBlocking { service.statementTransactions(accountId, statementId, limit = 2, offset = 4) }

        val walked = (first.items + second.items + third.items).map { it.transactionId }
        assertEquals(5, walked.size)
        assertEquals(5, walked.distinct().size, "a page boundary repeated a booking")
        // Every page reports the statement's whole count, not its own.
        assertEquals(listOf(5L, 5L, 5L), listOf(first.total, second.total, third.total))
        assertEquals(listOf(0L, 2L, 4L), listOf(first.offset, second.offset, third.offset))
    }

    @Test
    fun `a statement with no bookings is an empty page, not an error`() {
        val accountId = account("DE89370400440532013000")
        val statementId = statement(accountId)

        val page = runBlocking { service.statementTransactions(accountId, statementId, limit = 100, offset = 0) }

        assertEquals(0, page.total)
        assertEquals(emptyList(), page.items)
    }

    /** A booking nobody re-delivered carries no duplicate hint — the flag must not default to a value. */
    @Test
    fun `a unique booking reports no duplicate`() {
        val accountId = account("DE89370400440532013000")
        val statementId =
            run {
                val stmt = statement(accountId)
                booking(stmt, day = 9, amount = "12.5000")
                stmt
            }

        val page = runBlocking { service.statementTransactions(accountId, statementId, limit = 100, offset = 0) }

        assertNull(page.items.single().duplicateOfTransactionId)
    }
}
