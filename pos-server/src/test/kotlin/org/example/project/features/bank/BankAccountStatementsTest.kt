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
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `GET /api/bank-accounts/{id}/statements` — the statements one account holds.
 *
 * This is the only place a per-account statement history exists. The list endpoint reports gaps as
 * `continuityBreaks`, a list of bare statement ids that a client can only render as database keys;
 * here each statement carries its own `continuityBreak` flag beside the period it covers, which is
 * what a continuity strip can actually be drawn from.
 */
@Tag("testdb")
class BankAccountStatementsTest : AccountingScopeTest() {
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

    private fun ibanOf(accountId: Long): String = checkNotNull(tx { accounts.findById(accountId) }).iban

    private fun statement(
        accountId: Long?,
        month: Int,
        opening: String?,
        closing: String?,
        number: String? = null,
    ): Long =
        seed.statementRow(
            accountIban = null,
            bankAccountId = accountId,
            "statement_number" to number,
            "statement_date" to LocalDateTime(2027, month, 28, 0, 0),
            "period_start" to LocalDateTime(2027, month, 1, 0, 0),
            "period_end" to LocalDateTime(2027, month, 28, 0, 0),
            "opening_balance" to opening?.let { BigDecimal(it) },
            "closing_balance" to closing?.let { BigDecimal(it) },
            "created_at" to LocalDateTime(2027, month, 28, 0, 0),
        )

    /** Marks [statementId] as overlapping [earlierId], as the import records it. */
    private fun overlaps(
        statementId: Long,
        earlierId: Long,
    ) {
        seed.rows.update("bank_statement", set = mapOf("overlapping_statement_id" to earlierId), where = mapOf("id" to statementId))
    }

    @Test
    fun `statements come back oldest first with their period and balances`() {
        val ibanOf =
            run {
                val acc = account("DE89370400440532013000")
                statement(acc, month = 2, opening = "100.0000", closing = "250.0000", number = "2027/02")
                statement(acc, month = 1, opening = "0.0000", closing = "100.0000", number = "2027/01")
                acc to ibanOf(acc)
            }

        val response = runBlocking { service.statementsFor(ibanOf.first) }

        assertEquals(ibanOf.second, response.iban)
        assertEquals(listOf("2027/01", "2027/02"), response.items.map { it.statementNumber })
        assertEquals(listOf("0.00", "100.00"), response.items.map { it.openingBalance })
        assertEquals(listOf("100.00", "250.00"), response.items.map { it.closingBalance })
        assertEquals("2027-01-01T00:00", response.items.first().periodStart)
    }

    /** The whole point: the gap is on the statement that fails to continue, not in a separate list. */
    @Test
    fun `a statement whose opening balance does not continue the previous one is flagged`() {
        val accountId =
            run {
                val acc = account("DE89370400440532013000")
                statement(acc, month = 1, opening = "0.0000", closing = "100.0000")
                // March opens at 400 — February is missing.
                statement(acc, month = 3, opening = "400.0000", closing = "450.0000")
                acc
            }

        val items = runBlocking { service.statementsFor(accountId) }.items

        assertFalse(items[0].continuityBreak, "the first statement continues nothing and is never a break")
        assertTrue(items[1].continuityBreak)
    }

    /** T5-9: the overlap the import recorded reaches the statement list, not only its bookings. */
    @Test
    fun `a statement that overlaps an earlier import carries the earlier statement's id`() {
        val (accountId, januaryId) =
            run {
                val acc = account("DE89370400440532013000")
                val january = statement(acc, month = 1, opening = "0.0000", closing = "100.0000")
                val reExport = statement(acc, month = 1, opening = "0.0000", closing = "100.0000")
                overlaps(reExport, january)
                acc to january
            }

        val items = runBlocking { service.statementsFor(accountId) }.items

        assertEquals(listOf(null, januaryId), items.map { it.overlappingStatementId })
    }

    /**
     * E2E 18.6: February, then March, then a byte-different re-export of March. One statement is
     * missing (Feb closes 2394.16, March opens 3200.00) — but the re-export, which repeats March,
     * was counted as a second "Auszug fehlt" because its opening does not continue March's closing.
     * Nothing can be missing between two statements that cover the same period.
     */
    @Test
    fun `an overlapping re-import adds no second gap`() {
        val (accountId, marchId) =
            run {
                val acc = account("DE89370400440532013000")
                statement(acc, month = 2, opening = "1234.5600", closing = "2394.1600")
                val march = statement(acc, month = 3, opening = "3200.0000", closing = "3550.0100")
                val reExport = statement(acc, month = 3, opening = "3200.0000", closing = "3550.0100")
                overlaps(reExport, march)
                acc to march
            }

        val items = runBlocking { service.statementsFor(accountId) }.items
        assertEquals(listOf(false, true, false), items.map { it.continuityBreak })

        val listed = runBlocking { service.list() }.items.single { it.id == accountId }
        assertEquals(listOf(marchId), listed.continuityBreaks, "one missing statement is one gap")
    }

    /**
     * The same overlap in the other order: a quarter export (Jan–Mar) imported after March sorts
     * BEFORE March, because its period starts earlier. March then repeats the tail of the quarter
     * rather than continuing it, and is no more a gap than the re-export above.
     */
    @Test
    fun `a longer re-export sorting before the statement it overlaps adds no gap either`() {
        val accountId =
            run {
                val acc = account("DE89370400440532013000")
                val march = statement(acc, month = 3, opening = "300.0000", closing = "450.0000")
                val quarter = statement(acc, month = 1, opening = "0.0000", closing = "450.0000")
                overlaps(quarter, march)
                statement(acc, month = 4, opening = "450.0000", closing = "500.0000")
                acc
            }

        val items = runBlocking { service.statementsFor(accountId) }.items
        assertTrue(items.none { it.continuityBreak }, "breaks: ${items.map { it.continuityBreak }}")
    }

    /** The overlap rule must not swallow a real gap AFTER a duplicate. */
    @Test
    fun `a real gap after an overlapping re-import is still reported`() {
        val (accountId, aprilId) =
            run {
                val acc = account("DE89370400440532013000")
                val january = statement(acc, month = 1, opening = "0.0000", closing = "100.0000")
                val reExport = statement(acc, month = 1, opening = "0.0000", closing = "100.0000")
                overlaps(reExport, january)
                // February and March are missing.
                val april = statement(acc, month = 4, opening = "700.0000", closing = "800.0000")
                acc to april
            }

        val listed = runBlocking { service.list() }.items.single { it.id == accountId }
        assertEquals(listOf(aprilId), listed.continuityBreaks)
    }

    @Test
    fun `an unbroken run has no breaks`() {
        val accountId =
            run {
                val acc = account("DE89370400440532013000")
                statement(acc, month = 1, opening = "0.0000", closing = "100.0000")
                // Scale differs on purpose: 100.00 must continue 100.0000, since the column is
                // DECIMAL(19,4) and a parser may hand us two decimals.
                statement(acc, month = 2, opening = "100.00", closing = "250.0000")
                acc
            }

        assertTrue(runBlocking { service.statementsFor(accountId) }.items.none { it.continuityBreak })
    }

    /** "Cannot tell" must not read as "all fine" in a check whose whole purpose is completeness. */
    @Test
    fun `a missing balance counts as a break`() {
        val accountId =
            run {
                val acc = account("DE89370400440532013000")
                statement(acc, month = 1, opening = "0.0000", closing = null)
                statement(acc, month = 2, opening = "100.0000", closing = "250.0000")
                acc
            }

        assertTrue(runBlocking { service.statementsFor(accountId) }.items[1].continuityBreak)
    }

    @Test
    fun `another account's statements are not included`() {
        val mine =
            run {
                val a = account("DE89370400440532013000")
                val b = account("DE02120300000000202051")
                statement(a, month = 1, opening = "0.0000", closing = "100.0000", number = "meins")
                statement(b, month = 1, opening = "0.0000", closing = "999.0000", number = "fremd")
                // An unassigned statement is nobody's until it is assigned.
                statement(null, month = 1, opening = "0.0000", closing = "5.0000", number = "unzugeordnet")
                a
            }

        assertEquals(listOf("meins"), runBlocking { service.statementsFor(mine) }.items.map { it.statementNumber })
    }

    @Test
    fun `an account with no statements returns an empty list, not an error`() {
        val accountId = account("DE89370400440532013000")

        assertTrue(runBlocking { service.statementsFor(accountId) }.items.isEmpty())
    }

    @Test
    fun `an unknown account is a 404`() {
        assertFailsWith<PosException> { runBlocking { service.statementsFor(999_999L) } }
        Unit
    }
}
