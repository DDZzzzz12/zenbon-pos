package org.example.project.features.bank

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.bank.data.repository.BANK_ACCOUNT_IBAN_KEY
import org.example.project.features.bank.data.repository.BankAccountRepositoryImpl
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.bank.domain.repository.DuplicateBankAccountIbanException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [BankAccountRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine]. Every call runs inside the engine's
 * own write transaction, as the services run it.
 */
abstract class BankAccountRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: BankAccountRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = BankAccountRepositoryImpl(engine) { now }
        // The shop_info stub the foreign key points at: shop_id is its only column this repository reads.
        write { engine.driver.execute(null, "INSERT INTO shop_info (shop_id) VALUES (1)", 0) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun account(
        iban: String,
        bankName: String? = null,
        bic: String? = null,
    ) = write { repository.create(NewBankAccount(1L, iban, bic, bankName, null, null, "EUR")) }

    private fun deactivate(id: Long) = write { engine.driver.execute(null, "UPDATE bank_account SET is_active = FALSE WHERE id = $id", 0) }

    @Test
    fun `create stores the IBAN canonical and blank optionals as null and returns the stored row`() {
        val stored =
            write {
                repository.create(
                    NewBankAccount(1L, "de89 3704 0044 0532 0130 00", "  ", "", "Shop GmbH", " ", "EUR"),
                )
            }

        assertEquals("DE89370400440532013000", stored.iban)
        assertNull(stored.bic)
        assertNull(stored.bankName)
        assertEquals("Shop GmbH", stored.accountHolder)
        assertNull(stored.ledgerAccount)
        assertEquals("EUR", stored.currency)
        assertEquals(1L, stored.shopId)
        assertTrue(stored.isActive)
        assertEquals(now, stored.createdAt)
        assertNull(stored.updatedAt)
        assertEquals(stored, write { repository.findById(stored.id) })
    }

    @Test
    fun `findByIban ignores spacing and case and is null for null, blank and unknown`() {
        val stored = account("DE89370400440532013000", "Commerzbank")

        assertEquals(stored.id, write { repository.findByIban("de89 3704 0044 0532 0130 00") }?.id)
        assertNull(write { repository.findByIban("DE00000000000000000000") })
        assertNull(write { repository.findByIban(null) })
        assertNull(write { repository.findByIban("   ") })
    }

    @Test
    fun `findById of an unknown id is null`() {
        assertNull(write { repository.findById(9_999L) })
    }

    @Test
    fun `a second account with the same IBAN in other spacing is refused`() {
        account("DE89370400440532013000")

        assertFailsWith<IllegalStateException> { account("de89 3704 0044 0532 0130 00") }
    }

    @Test
    fun `a duplicate IBAN lost on the unique index is the duplicate signal with the engine's violation as its cause`() {
        account("DE89370400440532013000")

        // Straight to create, with no findByIban first: the shape of a concurrent create that lost the race.
        val thrown = assertFailsWith<DuplicateBankAccountIbanException> { account("de89 3704 0044 0532 0130 00") }

        val cause = assertNotNull(thrown.cause, "the driver's exception must be kept")
        assertTrue(engine.errors.violates(cause, BANK_ACCOUNT_IBAN_KEY), "the cause must be the unique-index violation: $cause")
    }

    @Test
    fun `listActive excludes inactive accounts and puts a missing bank name last`() {
        val b = account("DE89370400440532013000", "B")
        val missing = account("DE02120300000000202051", null)
        val a = account("DE02500105170137075030", "A")
        val closed = account("DE75512108001245126199", "Z")
        deactivate(closed.id)

        assertEquals(listOf(a.id, b.id, missing.id), write { repository.listActive() }.map { it.id })
    }

    @Test
    fun `listActive orders two equal bank names by id`() {
        val first = account("DE89370400440532013000", "Same")
        val second = account("DE02120300000000202051", "Same")

        assertEquals(listOf(first.id, second.id), write { repository.listActive() }.map { it.id })
    }

    @Test
    fun `countAll counts inactive accounts too`() {
        assertEquals(0L, write { repository.countAll() })
        account("DE89370400440532013000")
        deactivate(account("DE02120300000000202051").id)

        assertEquals(2L, write { repository.countAll() })
    }
}
