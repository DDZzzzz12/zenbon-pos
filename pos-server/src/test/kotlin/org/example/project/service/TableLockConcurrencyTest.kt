package org.example.project.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.service.RTableService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.currentSessionId
import org.example.project.testutils.seed.services.selectTableForUpdate
import org.example.project.testutils.seed.services.tableStatus
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `r_table` row lock through the real services of the app graph, on TestDb (real Postgres since step 5 S4l; it
 * ran on H2 through the Exposed bridge before).
 *
 * The lock cases run two transactions: A takes a lock and holds its transaction open for 300 ms, B starts
 * once A holds it. B's lock must return only after A's block ended (its commit begins there), or, on a
 * different table, before. The plain `SELECT ... FOR UPDATE` on `r_table` is the form the fiscal Z-Bon's lock had
 * (an Exposed `forUpdate()` on H2), so the second case also pins that a Z-Bon closing and a table open exclude each
 * other.
 */
@Tag("testdb")
class TableLockConcurrencyTest {
    private lateinit var db: TestDbScope
    private val tables get() = db.seed.repository<RTableRepository>()

    /**
     * A runs [lockA] and keeps its transaction open for 300 ms; B, once A holds its lock, runs [lockB]. Returns
     * (the instant A's block ended and its commit began, the instant B's lock returned), in nanoseconds.
     */
    private fun race(
        lockA: () -> Unit,
        lockB: () -> Unit,
    ): Pair<Long, Long> {
        val aLocked = CountDownLatch(1)
        return runBlocking {
            val a =
                async(Dispatchers.IO) {
                    db.engine.transactor.run(write = true) {
                        lockA()
                        aLocked.countDown()
                        Thread.sleep(HOLD_MILLIS)
                        System.nanoTime()
                    }
                }
            val b =
                async(Dispatchers.IO) {
                    check(aLocked.await(10, TimeUnit.SECONDS)) { "A never locked" }
                    db.engine.transactor.run(write = true) {
                        lockB()
                        System.nanoTime()
                    }
                }
            a.await() to b.await()
        }
    }

    private fun selectForUpdate(tableId: Long) {
        check(db.selectTableForUpdate(tableId))
    }

    private fun lockRow(tableId: Long) {
        check(tables.lockRow(tableId))
    }

    @Test
    fun `two concurrent opens of one free table share one session`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                db.seed.shop()
                val employee =
                    db.seed
                        .manager(employeeNumber = "TL_MGR", username = "tl_mgr")
                        .id
                        .toString()
                val tableId = db.seed.table(tableNumber = "TL_OPEN").id
                val service = GlobalContext.get().get<RTableService>()
                val start = CountDownLatch(1)

                val (first, second) =
                    runBlocking {
                        val a = async(Dispatchers.IO) { start.await().let { service.getOrCreateSessionByTableId(tableId, employee).id } }
                        val b = async(Dispatchers.IO) { start.await().let { service.getOrCreateSessionByTableId(tableId, employee).id } }
                        start.countDown()
                        a.await() to b.await()
                    }

                assertEquals(first, second, "both opens must return the one session")
                val sessions = db.sql.longs("SELECT table_session_id FROM table_session WHERE table_id = ?", tableId)
                assertEquals(listOf(first), sessions, "exactly one table_session row")
                assertEquals(first, db.currentSessionId(tableId))
                assertEquals(TableStatus.OCCUPIED.name, db.tableStatus(tableId))
            },
        ) { _, _ -> }

    @Test
    fun `lockRow blocks behind a SELECT FOR UPDATE and vice versa`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val tableId = db.seed.table(tableNumber = "TL_ZBON").id

                val (forUpdateCommitting, lockRowReturned) = race({ selectForUpdate(tableId) }, { lockRow(tableId) })
                assertTrue(lockRowReturned >= forUpdateCommitting, "lockRow returned while a FOR UPDATE held the row")

                val (lockRowCommitting, forUpdateReturned) = race({ lockRow(tableId) }, { selectForUpdate(tableId) })
                assertTrue(forUpdateReturned >= lockRowCommitting, "FOR UPDATE returned while lockRow held the row")

                val (firstCommitting, secondReturned) = race({ lockRow(tableId) }, { lockRow(tableId) })
                assertTrue(secondReturned >= firstCommitting, "a second lockRow returned while the first held the row")
            },
        ) { _, _ -> }

    @Test
    fun `lockRow on another table does not wait`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val first = db.seed.table(tableNumber = "TL_A").id
                val second = db.seed.table(tableNumber = "TL_B").id

                val (aCommitting, bReturned) = race({ lockRow(first) }, { lockRow(second) })

                assertTrue(bReturned < aCommitting, "B waited for A although they locked different tables")
            },
        ) { _, _ -> }

    private companion object {
        const val HOLD_MILLIS = 300L
    }
}
