package org.example.project.features.order

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestRows
import org.example.project.db.EcrTestSeeds
import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.NewCancellation
import org.example.project.features.order.domain.repository.CancellationRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [CancellationRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The rows go in against the sort (latest first), two share a `created_at`, and the earlier of
 * that pair is updated last, so on PostgreSQL only the ORDER BY can put the list right.
 */
abstract class CancellationRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: CancellationRepositoryImpl

    /** The repository whose writes stamp `created_at` with [NOW]. */
    private lateinit var writer: CancellationRepositoryImpl

    private lateinit var employee: UUID
    private var line = 0L
    private var session = 0L
    private var product = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = CancellationRepositoryImpl(engine)
        writer = CancellationRepositoryImpl(engine) { NOW }
        write {
            val driver = engine.driver
            employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
            EcrTestSeeds.vat(driver, "V19")
            line = newLine()
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(
        hour: Int,
        minute: Int = 0,
    ) = LocalDateTime(2030, 1, 1, hour, minute, 0, 0)

    private fun cancellation(
        createdAt: LocalDateTime,
        isTraining: Boolean = false,
        batchId: String? = null,
    ): Long = write { EcrTestSeeds.cancellation(engine.driver, line, employee, createdAt, isTraining = isTraining, batchId = batchId) }

    @Test
    fun `createdBetween is inclusive, drops training rows, ordered by created_at then id`() {
        cancellation(at(13)) // after the window
        val end = cancellation(at(12), batchId = "b-2")
        val tieFirst = cancellation(at(11), batchId = "b-1")
        val tieSecond = cancellation(at(11), batchId = "b-1")
        val training = cancellation(at(11, 30), isTraining = true)
        val start = cancellation(at(10))
        cancellation(at(9, 59)) // before the window
        // tieFirst has the lower id; touching it puts its row version behind tieSecond in a heap scan.
        write {
            engine.driver.execute(null, "UPDATE cancellation SET reason = 'Guest left' WHERE id = ?", 1) { bindLong(0, tieFirst) }
        }

        val inWindow = write { repository.createdBetween(at(10), at(12)) }

        assertEquals(listOf(start, tieFirst, tieSecond, end), inWindow.map { it.id })
        assertEquals(
            CancellationRecord(
                id = tieFirst,
                orderItemId = line,
                reason = "Guest left",
                employeeId = employee,
                createdAt = at(11),
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
                batchId = "b-1",
                zBonId = null,
                tseTransactionId = null,
            ),
            inWindow[1],
        )
        assertEquals(
            listOf(start, tieFirst, tieSecond, training, end),
            write { repository.createdBetween(at(10), at(12), includeTraining = true) }.map { it.id },
        )
    }

    @Test
    fun `insertBatch then createdBetween reads every field`() {
        val training = UUID.randomUUID()
        write {
            EcrTestSeeds.employee(engine.driver, training)
            writer.insertBatch(
                listOf(
                    NewCancellation(orderItemId = line, reason = "Guest left", employeeId = employee, isTraining = false, batchId = "batch-1"),
                    NewCancellation(orderItemId = line, reason = null, employeeId = training, isTraining = true, batchId = "batch-1"),
                ),
            )
            writer.insertBatch(emptyList())
        }

        val rows = write { repository.createdBetween(NOW, NOW, includeTraining = true) }

        assertEquals(2, rows.size)
        assertEquals(
            listOf(
                CancellationRecord(rows[0].id, line, "Guest left", employee, NOW, TseSigningStatus.PENDING, false, "batch-1", null, null),
                CancellationRecord(rows[1].id, line, null, training, NOW, TseSigningStatus.PENDING, true, "batch-1", null, null),
            ),
            rows,
            "every field as written, PENDING, in list order",
        )
        assertTrue(rows[0].id < rows[1].id)
        assertEquals(listOf<Long?>(null, null), write { rows.map { tseLink(it.id).first } }, "no TSE transaction yet")
    }

    @Test
    fun `recordSigning touches only its batch`() {
        write {
            writer.insertBatch(listOf(newRow("batch-a"), newRow("batch-a")))
            writer.insertBatch(listOf(newRow("batch-b")))
            engine.driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 55) }
        }
        val ids = write { repository.createdBetween(NOW, NOW) }.groupBy({ it.batchId!! }, { it.id })

        assertEquals(2, write { writer.recordSigning("batch-a", 55, TseSigningStatus.SIGNED) })
        assertEquals(
            mapOf("batch-a" to listOf(55L to "SIGNED", 55L to "SIGNED"), "batch-b" to listOf(null to "PENDING")),
            write { ids.mapValues { (_, rows) -> rows.map(::tseLink) } },
        )

        assertEquals(2, write { writer.recordSigning("batch-a", null, TseSigningStatus.FAILED) })
        assertEquals(listOf(55L to "FAILED", 55L to "FAILED"), write { ids.getValue("batch-a").map(::tseLink) }, "a null id leaves the link")

        assertEquals(1, write { writer.setSigningStatus("batch-b", TseSigningStatus.FAILED) })
        assertEquals(listOf(null to "FAILED"), write { ids.getValue("batch-b").map(::tseLink) })
        assertEquals(listOf(55L to "FAILED", 55L to "FAILED"), write { ids.getValue("batch-a").map(::tseLink) })

        assertEquals(0, write { writer.recordSigning("batch-none", 55, TseSigningStatus.SIGNED) })
        assertEquals(0, write { writer.setSigningStatus("batch-none", TseSigningStatus.SIGNED) })
    }

    @Test
    fun `deleteBatch deletes only its batch`() {
        write {
            writer.insertBatch(listOf(newRow("batch-a"), newRow("batch-a")))
            writer.insertBatch(listOf(newRow("batch-b")))
        }
        val unbatched = cancellation(NOW)

        assertEquals(2, write { writer.deleteBatch("batch-a") })
        assertEquals(0, write { writer.deleteBatch("batch-a") })

        assertEquals(
            listOf("batch-b", null),
            write { repository.createdBetween(NOW, NOW) }.sortedBy { it.id }.map { it.batchId },
        )
        assertTrue(write { repository.createdBetween(NOW, NOW) }.any { it.id == unbatched })
    }

    @Test
    fun `legacy items are signed on their lowest-id cancellation row only`() {
        val (items, rows) =
            write {
                val a = newLine()
                val b = newLine()
                listOf(a, b) to listOf(legacyRow(a), legacyRow(b), legacyRow(a))
            }
        val (aFirst, bOnly, aSecond) = rows
        // The lowest-id row is rewritten, so a PostgreSQL heap scan meets the duplicate first; only MIN(id) picks right.
        write {
            engine.driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 55) }
            engine.driver.execute(null, "UPDATE cancellation SET reason = 'again' WHERE id = ?", 1) { bindLong(0, aFirst) }
        }

        assertEquals(2, write { writer.recordSigningOfLegacyItems(items, 55, TseSigningStatus.SIGNED) })
        assertEquals(
            listOf(55L to "SIGNED", 55L to "SIGNED", null to "PENDING"),
            write { listOf(aFirst, bOnly, aSecond).map(::tseLink) },
            "the lowest-id row of each item; the duplicate untouched",
        )
        val (a, b) = items
        assertEquals(2, write { writer.recordSigningOfLegacyItems(listOf(a, a, b), 55, TseSigningStatus.SIGNED) }, "a repeated id counts once")
        assertEquals(0, write { writer.recordSigningOfLegacyItems(listOf(line + 10_000), 55, TseSigningStatus.SIGNED) }, "an unknown item")
        assertEquals(0, write { writer.recordSigningOfLegacyItems(emptyList(), 55, TseSigningStatus.SIGNED) })
    }

    @Test
    fun `legacy items with a null transaction keep the link`() {
        val (linkedItem, unlinkedItem) = write { newLine() to newLine() }
        val linked = write { legacyRow(linkedItem) }
        val unlinked = write { legacyRow(unlinkedItem) }
        write {
            engine.driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 66) }
            engine.driver.execute(null, "UPDATE cancellation SET tse_transaction_id = 66 WHERE id = ?", 1) { bindLong(0, linked) }
        }

        assertEquals(2, write { writer.recordSigningOfLegacyItems(listOf(linkedItem, unlinkedItem), null, TseSigningStatus.FAILED) })
        assertEquals(listOf(66L to "FAILED", null to "FAILED"), write { listOf(linked, unlinked).map(::tseLink) })
    }

    @Test
    fun `legacy items over 1201 ids cross the chunk boundary`() {
        val seeded = write { (1..1201).map { newLine().let { item -> item to legacyRow(item) } } }
        val duplicate = write { legacyRow(seeded.last().first) }
        write { engine.driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 55) } }

        assertEquals(1201, write { writer.recordSigningOfLegacyItems(seeded.map { it.first }, 55, TseSigningStatus.SIGNED) })
        assertEquals(List(1201) { 55L to "SIGNED" }, write { seeded.map { tseLink(it.second) } })
        assertEquals(null to "PENDING", write { tseLink(duplicate) }, "the last chunk still picks the lowest id")
    }

    private fun newLine(): Long = EcrTestSeeds.orderItem(engine.driver, session, product, "V19", itemStatus = "CANCELLED")

    /** A cancellation of [item] without a batch id, as the rows queued before the batch id carry. */
    private fun legacyRow(item: Long): Long = EcrTestSeeds.cancellation(engine.driver, item, employee, NOW)

    private fun newRow(batchId: String) = NewCancellation(orderItemId = line, reason = "Storno", employeeId = employee, isTraining = false, batchId = batchId)

    /** The `tse_transaction_id` and `tse_signing_status` of cancellation [id]. */
    private fun tseLink(id: Long): Pair<Long?, String> =
        engine.driver
            .executeQuery(
                null,
                "SELECT tse_transaction_id, tse_signing_status FROM cancellation WHERE id = ?",
                { cursor ->
                    check(cursor.next().value) { "cancellation $id is missing" }
                    QueryResult.Value(cursor.getLong(0) to cursor.getString(1)!!)
                },
                1,
            ) { bindLong(0, id) }
            .value

    private companion object {
        val CANCELLATION_COLUMNS_BUT_ZBON =
            listOf("order_item_id", "reason", "user_mapping_id", "created_at", "tse_signing_status", "is_training", "batch_id", "tse_transaction_id")

        /** The clock [writer] stamps `created_at` with. */
        val NOW = LocalDateTime(2030, 1, 2, 18, 45, 12)
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): CancellationRepository = CancellationRepositoryImpl(engine)

    /** Every column of cancellation [id] but `zbon_id`, as text. */
    private fun cancellationRow(id: Long) = EcrTestRows.columns(engine.driver, "cancellation", "id", id, CANCELLATION_COLUMNS_BUT_ZBON)

    @Test
    fun `closing unclosedCreatedAfter is strict, keeps training, skips closed rows, by id`() {
        val bound = at(10)
        val ids =
            write {
                val driver = engine.driver
                val zBon = EcrTestSeeds.zbon(driver)
                val atBound = EcrTestSeeds.cancellation(driver, line, employee, bound)
                val late = EcrTestSeeds.cancellation(driver, line, employee, at(15))
                val justAfter = EcrTestSeeds.cancellation(driver, line, employee, LocalDateTime(2030, 1, 1, 10, 0, 0, 1_000))
                val training = EcrTestSeeds.cancellation(driver, line, employee, at(12), isTraining = true)
                val before = EcrTestSeeds.cancellation(driver, line, employee, at(9))
                val closed = EcrTestSeeds.cancellation(driver, line, employee, at(11))
                driver.execute(null, "UPDATE cancellation SET zbon_id = ? WHERE id = ?", 2) {
                    bindLong(0, zBon)
                    bindLong(1, closed)
                }
                // Rewrites the latest one last, so on PostgreSQL its row moves behind the others in a heap scan.
                driver.execute(null, "UPDATE cancellation SET reason = ? WHERE id = ?", 2) {
                    bindString(0, "moved")
                    bindLong(1, late)
                }
                listOf(atBound, late, justAfter, training, before)
            }

        val after = write { closingRepository(engine).unclosedCreatedAfter(bound) }

        assertEquals(listOf(ids[1], ids[2], ids[3]), after.map { it.id }, "strictly after, training kept, closed left out, by id (not created_at)")
        assertEquals(
            write {
                repository.createdBetween(at(0), at(23), includeTraining = true)
            }.filter { it.id in after.map(CancellationRecord::id) }.sortedBy { it.id },
            after,
        )
    }

    @Test
    fun `closing stampZBon writes only zbon_id and only the given ids`() {
        val (rows, zBon) = write { (1..3).map { EcrTestSeeds.cancellation(engine.driver, line, employee, at(10)) } to EcrTestSeeds.zbon(engine.driver) }
        val before = write { rows.associateWith(::cancellationRow) }
        val closing = closingRepository(engine)

        assertEquals(2, write { closing.stampZBon(listOf(rows[2], rows[0], rows[2], rows[2] + 1000), zBon) })

        write {
            assertEquals(listOf(zBon, null, zBon), rows.map { EcrTestRows.zBonId(engine.driver, "cancellation", "id", it) })
            rows.forEach { assertEquals(before[it], cancellationRow(it), "cancellation $it: no other column changed") }
        }
        assertEquals(0, write { closing.stampZBon(emptyList(), zBon) })
    }

    @Test
    fun `closing stampZBon chunks past 500 ids`() {
        val (rows, zBon) = write { (1..1_001).map { EcrTestSeeds.cancellation(engine.driver, line, employee, at(10)) } to EcrTestSeeds.zbon(engine.driver) }
        val other = write { EcrTestSeeds.cancellation(engine.driver, line, employee, at(10)) }

        assertEquals(1_001, write { closingRepository(engine).stampZBon(rows.reversed() + rows.take(3), zBon) })

        assertEquals(1_001L, write { EcrTestRows.countInZBon(engine.driver, "cancellation", zBon) })
        assertNull(write { EcrTestRows.zBonId(engine.driver, "cancellation", "id", other) })
    }

    /** The repository the DSFinV-K export cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun exportRepository(engine: DatabaseEngine): CancellationRepository = CancellationRepositoryImpl(engine)

    /** Sets cancellation [id]'s `zbon_id`. */
    private fun putInZBon(
        id: Long,
        zBon: Long?,
    ) = engine.driver.execute(null, "UPDATE cancellation SET zbon_id = ? WHERE id = ?", 2) {
        bindLong(0, zBon)
        bindLong(1, id)
    }

    /** Rewrites cancellation [id], so a PostgreSQL heap scan meets its row after the others. */
    private fun touch(id: Long) = engine.driver.execute(null, "UPDATE cancellation SET reason = 'touched' WHERE id = ?", 1) { bindLong(0, id) }

    /** Every cancellation, training rows included, by id: what the export reads must equal. */
    private fun allRecords(): Map<Long, CancellationRecord> =
        repository.createdBetween(LocalDateTime(2000, 1, 1, 0, 0), LocalDateTime(2100, 1, 1, 0, 0), includeTraining = true).associateBy { it.id }

    @Test
    fun `export byZBons returns the cancellations of the given closings by id, with their closing and TSE link`() {
        val (closings, rows) =
            write {
                val driver = engine.driver
                val closings = (1..3).map { EcrTestSeeds.zbon(driver) }
                val rows = (1..5).map { EcrTestSeeds.cancellation(driver, line, employee, at(10 + it), isTraining = it == 5) }
                listOf(closings[1], closings[0], null, closings[2], closings[1]).zip(rows).forEach { (zBon, id) -> putInZBon(id, zBon) }
                driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 88) }
                driver.execute(null, "UPDATE cancellation SET tse_transaction_id = 88 WHERE id = ?", 1) { bindLong(0, rows[1]) }
                touch(rows[0])
                closings to rows
            }

        val found = write { exportRepository(engine).byZBons(listOf(closings[1], closings[0], closings[1], closings[2] + 1000)) }

        assertEquals(listOf(rows[0], rows[1], rows[4]), found.map { it.id }, "training kept, by id")
        assertEquals(listOf(closings[1], closings[0], closings[1]), found.map { it.zBonId }, "the closing round-trips")
        assertEquals(listOf(null, 88L, null), found.map { it.tseTransactionId }, "the TSE link round-trips")
        val all = write { allRecords() }
        assertEquals(found.map { all.getValue(it.id) }, found, "whole records")
        assertNull(all.getValue(rows[2]).zBonId, "a cancellation in no closing")
        assertEquals(emptyList(), write { exportRepository(engine).byZBons(emptyList()) })
    }

    @Test
    fun `export byOrderItemIds keys an item with one cancellation, an item with two or none has no key`() {
        val (items, rows) =
            write {
                val (once, twice, never) = Triple(newLine(), newLine(), newLine())
                val twiceFirst = legacyRow(twice)
                val onceOnly = legacyRow(once)
                val twiceSecond = legacyRow(twice)
                touch(onceOnly)
                listOf(once, twice, never) to listOf(onceOnly, twiceFirst, twiceSecond)
            }
        val (once, twice, never) = items

        val found = write { exportRepository(engine).byOrderItemIds(listOf(never, twice, once, once, never + 10_000)) }

        assertEquals(setOf(once), found.keys)
        assertEquals(write { allRecords() }.getValue(rows[0]), found.getValue(once), "whole record")
        assertTrue(write { exportRepository(engine).byOrderItemIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `export byOrderItemIds chunks past 500 item ids`() {
        val seeded = write { (1..1_001).map { newLine().let { item -> item to legacyRow(item) } } }
        val twice = write { seeded.last().first.also { legacyRow(it) } }

        val found = write { exportRepository(engine).byOrderItemIds(seeded.map { it.first }.reversed()) }

        assertEquals(seeded.dropLast(1).toMap(), found.mapValues { it.value.id }, "every item but the twice-cancelled one")
        assertTrue(twice !in found)
    }

    @Test
    fun `export byZBons chunks past 500 closing ids and keeps id order across chunks`() {
        val (closings, rows) =
            write {
                val driver = engine.driver
                val closings = (1..1_001).map { EcrTestSeeds.zbon(driver) }
                val rows = (1..1_001).map { EcrTestSeeds.cancellation(driver, line, employee, at(10)) }
                rows.zip(closings.reversed()).forEach { (id, zBon) -> putInZBon(id, zBon) }
                EcrTestSeeds.cancellation(driver, line, employee, at(10))
                closings to rows
            }

        assertEquals(rows, write { exportRepository(engine).byZBons(closings) }.map { it.id })
    }
}
