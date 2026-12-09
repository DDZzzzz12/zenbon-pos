package org.example.project.features.order

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.order.data.repository.ItemTransferRepositoryImpl
import org.example.project.features.order.domain.models.ItemTransferRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Behaviour [ItemTransferRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The order cases insert against the sort and update the lower id of a tie last, so on
 * PostgreSQL only the ORDER BY can put the list right.
 */
abstract class ItemTransferRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    /** `order_item_ids` values written as SQL literals on this engine; each must read back as `[3, 1, 2]`. */
    protected open val jsonLiterals: List<String> = emptyList()

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ItemTransferRepositoryImpl

    private lateinit var employee: UUID
    private val sessions = mutableListOf<Long>()

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ItemTransferRepositoryImpl(engine)
        write {
            val driver = engine.driver
            val locationType = EcrTestSeeds.locationType(driver)
            employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            repeat(4) { sessions += EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), employee) }
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(hour: Int) = LocalDateTime(2030, 1, 1, hour, 0, 0, 0)

    private fun transfer(
        from: Int,
        to: Int,
        time: LocalDateTime = at(10),
        itemIdsJson: String? = "[1]",
        legacyItemId: Long? = null,
    ): Long =
        write {
            EcrTestSeeds.itemTransfer(
                engine.driver,
                employee,
                sessions[from],
                sessions[to],
                time,
                itemIdsJson = itemIdsJson,
                legacyItemId = legacyItemId,
            )
        }

    private fun touch(id: Long) =
        write {
            engine.driver.execute(null, "UPDATE item_transfer SET reason = 'moved' WHERE id = ?", 1) { bindLong(0, id) }
        }

    @Test
    fun `itemIds decode from the JSON column`() {
        val id = transfer(0, 1, itemIdsJson = "[3,1,2]")

        assertEquals(
            listOf(ItemTransferRecord(id, listOf(3L, 1L, 2L), employee, sessions[0], sessions[1], at(10), null)),
            write { repository.bySession(sessions[0]) },
        )

        jsonLiterals.forEach { literal ->
            val literalId =
                write {
                    engine.driver.execute(
                        null,
                        "INSERT INTO item_transfer(order_item_ids, employee_id, from_table_id, to_table_id, transfer_time) " +
                            "VALUES ($literal, ?, ?, ?, ?)",
                        4,
                    ) {
                        bindString(0, employee.toString())
                        bindLong(1, sessions[2])
                        bindLong(2, sessions[3])
                        bindString(3, LocalDateTimeTextAdapter.encode(at(10)))
                    }
                    repository.bySession(sessions[2]).single().id
                }
            assertEquals(listOf(3L, 1L, 2L), write { repository.bySession(sessions[2]) }.single { it.id == literalId }.itemIds, literal)
        }
    }

    @Test
    fun `a legacy row reads its single order_item_id`() {
        val line =
            write {
                val driver = engine.driver
                val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
                EcrTestSeeds.vat(driver, "V19")
                EcrTestSeeds.orderItem(driver, sessions[0], product, "V19")
            }
        val legacy = transfer(0, 1, itemIdsJson = null, legacyItemId = line)

        val byId = write { repository.bySession(sessions[0]) }.associate { it.id to it.itemIds }

        assertEquals(mapOf(legacy to listOf(line)), byId)
    }

    @Test
    fun `a row with both shapes or neither is refused by item_transfer_shape_chk`() {
        val line =
            write {
                val driver = engine.driver
                val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
                EcrTestSeeds.vat(driver, "V19")
                EcrTestSeeds.orderItem(driver, sessions[0], product, "V19")
            }
        assertFailsWith<Exception> { transfer(0, 1, itemIdsJson = "[7,8]", legacyItemId = line) }
        assertFailsWith<Exception> { transfer(0, 1, itemIdsJson = null) }
        assertEquals(emptyList(), write { repository.bySession(sessions[0]) })
    }

    @Test
    fun `bySession matches either side`() {
        val into = transfer(0, 1, time = at(11))
        val out = transfer(1, 2, time = at(10))
        transfer(2, 3)
        touch(out)

        assertEquals(listOf(out, into), write { repository.bySession(sessions[1]) }.map { it.id })
        assertEquals(listOf(into), write { repository.bySession(sessions[0]) }.map { it.id })
    }

    @Test
    fun `between is inclusive, ordered by transfer_time then id`() {
        transfer(0, 1, time = at(13)) // after the window
        val end = transfer(0, 1, time = at(12))
        val tieFirst = transfer(1, 2, time = at(11))
        val tieSecond = transfer(2, 3, time = at(11))
        val start = transfer(0, 1, time = at(10))
        transfer(0, 1, time = LocalDateTime(2030, 1, 1, 9, 59, 59, 999_999_000)) // before the window
        touch(tieFirst)

        assertEquals(listOf(start, tieFirst, tieSecond, end), write { repository.between(at(10), at(12)) }.map { it.id })
    }

    @Test
    fun `insert stores the ids as JSON and reads them back in order`() {
        val fixed = ItemTransferRepositoryImpl(engine) { at(14) }

        val id = write { fixed.insert(listOf(9L, 3L, 5L), sessions[0], sessions[1], employee, "Tisch zusammengelegt") }

        assertEquals(
            listOf(ItemTransferRecord(id, listOf(9L, 3L, 5L), employee, sessions[0], sessions[1], at(14), "Tisch zusammengelegt")),
            write { repository.bySession(sessions[0]) },
        )
        val legacyItemIdIsNull =
            write {
                engine.driver
                    .executeQuery(
                        null,
                        "SELECT order_item_id FROM item_transfer WHERE id = ?",
                        { cursor -> QueryResult.Value(cursor.next().value && cursor.getLong(0) == null) },
                        1,
                    ) { bindLong(0, id) }
                    .value
            }
        assertTrue(legacyItemIdIsNull, "order_item_id stays NULL")
        val second = write { fixed.insert(listOf(1L), sessions[1], sessions[2], employee, null) }
        assertEquals(listOf(id, second), write { repository.bySession(sessions[1]) }.map { it.id })
    }

    @Test
    fun `insert writes exactly one row whatever the item count`() {
        write { repository.insert(listOf(1L, 2L, 3L, 4L, 5L), sessions[0], sessions[1], employee, null) }

        val rows =
            write {
                engine.driver
                    .executeQuery(null, "SELECT COUNT(*) FROM item_transfer", { cursor -> QueryResult.Value(cursor.next().value.let { cursor.getLong(0) }) }, 0)
                    .value
            }
        assertEquals(1L, rows, "one transfer event, not one row per line")
        assertEquals(listOf(5), write { repository.bySession(sessions[1]) }.map { it.itemIds.size })
    }

    @Test
    fun `an empty transfer is refused`() {
        assertFailsWith<IllegalArgumentException> {
            write { repository.insert(emptyList(), sessions[0], sessions[1], employee, null) }
        }
        assertEquals(emptyList(), write { repository.bySession(sessions[0]) })
    }
}
