package org.example.project.features.cardTerminal

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.cardTerminal.data.repository.CardSettlementRepositoryImpl
import org.example.project.features.cardTerminal.domain.models.CardSettlementDetailRecord
import org.example.project.features.cardTerminal.domain.models.CardSettlementRecord
import org.example.project.features.cardTerminal.domain.models.NewCardSettlement
import org.example.project.features.cardTerminal.domain.models.NewCardSettlementDetail
import org.example.project.features.cardTerminal.domain.repository.CardSettlementRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Behaviour [CardSettlementRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The clock is injected, so `created_at` is the test's.
 */
abstract class CardSettlementRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: CardSettlementRepository
    private val createdAt = LocalDateTime(2026, 11, 7, 23, 0, 0)
    private var terminal = 0L
    private var otherTerminal = 0L
    private var zbon = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = CardSettlementRepositoryImpl(engine) { createdAt }
        write {
            val shop = EcrTestSeeds.shop(engine.driver)
            terminal = EcrTestSeeds.cardTerminal(engine.driver, shop)
            otherTerminal = EcrTestSeeds.cardTerminal(engine.driver, shop)
            zbon = EcrTestSeeds.zbon(engine.driver)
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
        zbonId: Long? = zbon,
        time: LocalDateTime = at(12),
        success: Boolean = true,
        receipt: String? = "receipt\nlines",
    ) = NewCardSettlement(
        cardTerminalId = terminalId,
        zbonId = zbonId,
        settlementTime = time,
        success = success,
        resultCode = 0,
        receiptText = receipt,
        totalAmountCents = 3380,
        totalTransactionCount = 3,
    )

    private val details =
        listOf(
            NewCardSettlementDetail(cardType = 5, cardTypeName = "girocard", transactionCount = 2, totalAmountCents = 2000),
            NewCardSettlementDetail(cardType = 10, cardTypeName = "Visa", transactionCount = 1, totalAmountCents = 1380),
        )

    private fun create(
        new: NewCardSettlement,
        details: List<NewCardSettlementDetail> = emptyList(),
    ): CardSettlementRecord = write { repository.create(new, details) }

    private fun count(table: String): Long =
        engine.driver
            .executeQuery(null, "SELECT COUNT(*) FROM $table", { c ->
                c.next()
                QueryResult.Value(checkNotNull(c.getLong(0)))
            }, 0)
            .value

    @Test
    fun `create with two details is listed by zbon with every field and the details in id order`() {
        val created = create(new(), details)

        val first = created.details[0]
        val second = created.details[1]
        assertEquals(
            CardSettlementRecord(
                id = created.id,
                cardTerminalId = terminal,
                zbonId = zbon,
                settlementTime = at(12),
                success = true,
                resultCode = 0,
                receiptText = "receipt\nlines",
                totalAmountCents = 3380,
                totalTransactionCount = 3,
                createdAt = createdAt,
                details =
                    listOf(
                        CardSettlementDetailRecord(first.id, created.id, 5, "girocard", 2, 2000),
                        CardSettlementDetailRecord(second.id, created.id, 10, "Visa", 1, 1380),
                    ),
            ),
            created,
        )
        assert(first.id < second.id) { "details must come back in id order" }
        assertEquals(listOf(created), write { repository.listByZbon(zbon) })
    }

    @Test
    fun `null receipt text and null zbon are stored as null`() {
        val created = create(new(zbonId = null, receipt = null, success = false))

        assertNull(created.receiptText)
        assertNull(created.zbonId)
        assertEquals(emptyList(), created.details)
        assertEquals(emptyList(), write { repository.listByZbon(zbon) })
    }

    @Test
    fun `listByZbon returns only that zbon's settlements, each with its own details, ordered by id`() {
        val otherZbon = write { EcrTestSeeds.zbon(engine.driver) }
        val one = create(new(time = at(14)), details)
        create(new(zbonId = otherZbon), details.take(1))
        val two = create(new(time = at(9)), details.drop(1))

        assertEquals(listOf(one, two), write { repository.listByZbon(zbon) })
    }

    @Test
    fun `lastSuccessfulSettlementTime ignores failed rows and other terminals and returns the latest success`() {
        assertNull(write { repository.lastSuccessfulSettlementTime(terminal) })

        create(new(time = at(10)))
        create(new(time = at(16)))
        create(new(time = at(20), success = false))
        create(new(terminalId = otherTerminal, time = at(22)))

        assertEquals(at(16), write { repository.lastSuccessfulSettlementTime(terminal) })
        assertEquals(at(22), write { repository.lastSuccessfulSettlementTime(otherTerminal) })
    }

    @Test
    fun `only failed settlements means no last successful time`() {
        create(new(time = at(10), success = false))

        assertNull(write { repository.lastSuccessfulSettlementTime(terminal) })
    }

    @Test
    fun `deleting a settlement deletes its details`() {
        val created = create(new(), details)
        assertEquals(2, count("card_settlement_detail"))

        write { engine.driver.execute(null, "DELETE FROM card_settlement WHERE id = ${created.id}", 0) }

        assertEquals(0, count("card_settlement_detail"))
    }

    @Test
    fun `an unknown zbon is a foreign-key violation`() {
        val failure = assertFailsWith<Throwable> { create(new(zbonId = 99_999)) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `an unknown terminal is a foreign-key violation`() {
        val failure = assertFailsWith<Throwable> { create(new(terminalId = 99_999)) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
