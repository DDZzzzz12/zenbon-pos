package org.example.project.features.cardTerminal

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.cardTerminal.data.repository.CardTransactionRepositoryImpl
import org.example.project.features.cardTerminal.domain.models.CardTransactionRecord
import org.example.project.features.cardTerminal.domain.models.NewCardTransaction
import org.example.project.features.cardTerminal.domain.repository.CardTransactionRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Behaviour [CardTransactionRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The clock is injected, so `created_at` is the test's.
 */
abstract class CardTransactionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: CardTransactionRepository
    private val createdAt = LocalDateTime(2026, 11, 7, 23, 0, 0)
    private var terminal = 0L
    private var otherTerminal = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = CardTransactionRepositoryImpl(engine) { createdAt }
        write {
            val shop = EcrTestSeeds.shop(engine.driver)
            terminal = EcrTestSeeds.cardTerminal(engine.driver, shop)
            otherTerminal = EcrTestSeeds.cardTerminal(engine.driver, shop)
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(hour: Int) = LocalDateTime(2026, 11, 7, hour, 0, 0)

    private fun new(
        terminalId: Long = terminal,
        time: LocalDateTime = at(12),
        trace: String = "42",
    ) = NewCardTransaction(
        cardTerminalId = terminalId,
        traceNumber = trace,
        receiptNumber = "7",
        amountCents = 1690,
        currency = "EUR",
        cardType = 5,
        cardTypeName = "girocard",
        panLast4 = "1234",
        expiryDate = "2812",
        aid = "A0000000043060",
        paymentType = "Online",
        resultCode = 0,
        receiptTextMerchant = "line 1\nline 2",
        receiptTextCustomer = null,
        transactionTime = time,
    )

    private fun create(new: NewCardTransaction): CardTransactionRecord = write { repository.create(new) }

    /** A `payment` row (with its payment type, session and bill) to link to. */
    private fun seedPayment(): Long =
        write {
            val driver = engine.driver
            driver.execute(
                null,
                "INSERT INTO payment_type(\"name\", is_cash, is_voucher, creates_receivable, is_active, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                6,
            ) {
                bindString(0, "Card")
                bindBoolean(1, false)
                bindBoolean(2, false)
                bindBoolean(3, false)
                bindBoolean(4, true)
                bindString(5, "2030-01-01T00:00:00.000000")
            }
            val paymentTypeId =
                driver
                    .executeQuery(null, "SELECT MAX(id) FROM payment_type", { c ->
                        c.next()
                        QueryResult.Value(checkNotNull(c.getLong(0)))
                    }, 0)
                    .value
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val table = EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver))
            val session = EcrTestSeeds.tableSession(driver, table, employee)
            EcrTestSeeds.payment(driver, EcrTestSeeds.bill(driver, session, employee), paymentTypeId)
        }

    @Test
    fun `create stores every field with no payment`() {
        val created = create(new())

        assertEquals(
            CardTransactionRecord(
                id = created.id,
                paymentId = null,
                cardTerminalId = terminal,
                traceNumber = "42",
                receiptNumber = "7",
                amountCents = 1690,
                currency = "EUR",
                cardType = 5,
                cardTypeName = "girocard",
                panLast4 = "1234",
                expiryDate = "2812",
                aid = "A0000000043060",
                paymentType = "Online",
                resultCode = 0,
                receiptTextMerchant = "line 1\nline 2",
                receiptTextCustomer = null,
                transactionTime = at(12),
                createdAt = createdAt,
            ),
            created,
        )
        assertEquals(listOf(created), write { repository.listByTerminalSince(terminal, null) })
    }

    @Test
    fun `listByTerminalSince is the terminal's rows, strictly after since, ordered by id`() {
        val late = create(new(time = at(14), trace = "1"))
        val early = create(new(time = at(10), trace = "2"))
        val atSettlement = create(new(time = at(12), trace = "3"))
        create(new(terminalId = otherTerminal, time = at(15), trace = "4"))

        assertEquals(listOf(late, early, atSettlement), write { repository.listByTerminalSince(terminal, null) })
        assertEquals(listOf(late), write { repository.listByTerminalSince(terminal, at(12)) })
        assertEquals(listOf(late, atSettlement), write { repository.listByTerminalSince(terminal, at(11)) })
    }

    @Test
    fun `setPayment links the transaction to a payment`() {
        val created = create(new())
        val payment = seedPayment()

        assertTrue(write { repository.exists(created.id) })
        assertTrue(write { repository.paymentExists(payment) })
        write { repository.setPayment(created.id, payment) }

        assertEquals(listOf(created.copy(paymentId = payment)), write { repository.listByTerminalSince(terminal, null) })
    }

    @Test
    fun `exists and paymentExists are false for unknown ids`() {
        assertFalse(write { repository.exists(99_999) })
        assertFalse(write { repository.paymentExists(99_999) })
    }

    @Test
    fun `an unknown terminal is a foreign-key violation`() {
        val failure = assertFailsWith<Throwable> { create(new(terminalId = 99_999)) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
