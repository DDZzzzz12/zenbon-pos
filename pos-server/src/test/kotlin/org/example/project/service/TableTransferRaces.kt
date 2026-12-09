package org.example.project.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.table.domain.service.RTableService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.services.asLong
import org.example.project.testutils.seed.services.currentSessionId
import org.example.project.testutils.seed.services.tableStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The table-transfer races of `RTableServiceImpl.transferTable`, shared by [TableTransferConcurrencyTest] (the app's
 * service) and [TableLockPostgresConcurrencyTest] (a hand-built one), both on TestDb since step 5 (S4l). Each case
 * builds its own tables, numbered `prefix` plus a suffix of up to 3 characters (keep `prefix` to 7:
 * `r_table.table_number` is varchar(10)), releases both calls from one start latch on [Dispatchers.IO] and asserts the
 * end state with plain SQL over [db]. Sessions are opened through [service], so the fixtures take the same lock as
 * production.
 */
class TableTransferRaces(
    private val service: RTableService,
    private val manager: EmployeeRecord,
    private val db: TestDbScope,
) {
    private val managerId = manager.id.toString()

    /**
     * Two transfers of one occupied table to two free tables: exactly one wins, the loser answers 409/404, and the
     * session sits on exactly one target while the source and the other target are FREE with no pointer.
     */
    fun twoTransfersOfOneOccupiedTable(prefix: String) {
        val source = openTable("${prefix}_S")
        val first = db.seed.table(tableNumber = "${prefix}_T1").id
        val second = db.seed.table(tableNumber = "${prefix}_T2").id
        val sessionId = sessionOf(source)
        addOpenItem(sessionId)

        val (a, b) = race({ transfer(source, first) }, { transfer(source, second) })

        assertEquals(1, listOf(a, b).count { it.isSuccess }, "exactly one transfer must win: $a / $b")
        val loss = listOf(a, b).single { it.isFailure }.exceptionOrNull()
        assertIs<PosException>(loss, "the losing transfer must be refused, got $loss")
        assertTrue(loss.httpStatus in setOf(HttpStatusCode.Conflict, HttpStatusCode.NotFound), "loser status ${loss.httpStatus}")
        val winner = if (a.isSuccess) first else second
        val other = if (a.isSuccess) second else first
        assertFree(source, "source")
        assertFree(other, "the losing target")
        assertEquals(TableStatus.OCCUPIED.name, db.tableStatus(winner))
        assertEquals(sessionId, db.currentSessionId(winner), "the winning target points at the moved session")
        assertEquals(
            winner,
            db.sql.long("SELECT table_id FROM table_session WHERE table_session_id = ?", sessionId),
            "the session row sits on the winning target",
        )
        assertNoSharedPointer()
    }

    /**
     * A transfer of an occupied table to a free one racing an open of that free table: the target ends with exactly
     * one non-completed session, it is the target's pointer, every OPEN item of the source is on it, and the source
     * is FREE.
     */
    fun transferToFreeTableRacingItsOpen(prefix: String) {
        val source = openTable("${prefix}_S")
        val target = db.seed.table(tableNumber = "${prefix}_T").id
        val sourceSession = sessionOf(source)
        val moved = listOf(addOpenItem(sourceSession), addOpenItem(sourceSession))

        val (a, b) =
            race(
                { transfer(source, target) },
                { runBlocking { service.getOrCreateSessionByTableId(target, managerId) } },
            )

        assertTrue(a.isSuccess, "the transfer must succeed: $a")
        assertTrue(b.isSuccess, "the open must succeed: $b")
        assertFree(source, "source")
        assertSingleCurrentSessionHolds(target, moved)
        assertNoSharedPointer()
    }

    /** Two transfers into one occupied table at once (merges): every moved item lands on the target's one session. */
    fun twoMergesIntoOneOccupiedTable(prefix: String) {
        val first = openTable("${prefix}_S1")
        val second = openTable("${prefix}_S2")
        val target = openTable("${prefix}_T")
        val moved = listOf(addOpenItem(sessionOf(first)), addOpenItem(sessionOf(second)))
        addOpenItem(sessionOf(target))

        val (a, b) = race({ transfer(first, target) }, { transfer(second, target) })

        assertTrue(a.isSuccess && b.isSuccess, "both merges must succeed: $a / $b")
        assertFree(first, "first source")
        assertFree(second, "second source")
        assertSingleCurrentSessionHolds(target, moved)
        assertNoSharedPointer()
    }

    private fun transfer(
        source: Long,
        target: Long,
    ) = runBlocking {
        service.transferTable(
            sourceTableId = source,
            request =
                RTableDto.TransferTableRequestDto(
                    targetTableId = target,
                    targetEmployeeNumber = manager.employeeNumber,
                    reason = "race",
                ),
            managerId = managerId,
        )
    }

    private fun openTable(tableNumber: String): Long {
        val tableId = db.seed.table(tableNumber = tableNumber).id
        runBlocking { service.getOrCreateSessionByTableId(tableId, managerId) }
        return tableId
    }

    private fun sessionOf(tableId: Long): Long = checkNotNull(db.currentSessionId(tableId)) { "table $tableId has no session" }

    private fun addOpenItem(sessionId: Long): Long = db.seed.orderItemInSession(sessionId, ItemStatus.OPEN)

    private fun assertFree(
        tableId: Long,
        what: String,
    ) {
        assertEquals(TableStatus.FREE.name, db.tableStatus(tableId), "$what must be FREE")
        assertNull(db.currentSessionId(tableId), "$what must point at no session")
    }

    private fun assertSingleCurrentSessionHolds(
        tableId: Long,
        itemIds: List<Long>,
    ) {
        val open = db.sql.longs("SELECT table_session_id FROM table_session WHERE table_id = ? AND completed = false", tableId)
        assertEquals(1, open.size, "table $tableId must have exactly one non-completed session, has $open")
        assertEquals(TableStatus.OCCUPIED.name, db.tableStatus(tableId))
        assertEquals(open.single(), db.currentSessionId(tableId), "the target's pointer is its one open session")
        itemIds.forEach { itemId ->
            val item = db.sql.rows("SELECT item_status, table_session_id FROM t_order_item WHERE id = ?", itemId).single()
            assertEquals(ItemStatus.OPEN.name, item["item_status"])
            assertEquals(open.single(), item["table_session_id"].asLong(), "item $itemId must sit on the target's current session")
        }
    }

    /** No two tables point at one session. */
    private fun assertNoSharedPointer() {
        val pointers = db.sql.longs("SELECT current_table_session_id FROM r_table WHERE current_table_session_id IS NOT NULL")
        assertEquals(pointers.size, pointers.toSet().size, "two tables point at one session: $pointers")
    }

    /** Runs [a] and [b] at once on [Dispatchers.IO], both released by one start latch. */
    private fun <A, B> race(
        a: () -> A,
        b: () -> B,
    ): Pair<Result<A>, Result<B>> {
        val start = CountDownLatch(1)
        return runBlocking {
            val first = async(Dispatchers.IO) { awaitStart(start).let { runCatching(a) } }
            val second = async(Dispatchers.IO) { awaitStart(start).let { runCatching(b) } }
            start.countDown()
            first.await() to second.await()
        }
    }

    private fun awaitStart(start: CountDownLatch) = check(start.await(10, TimeUnit.SECONDS)) { "never started" }
}
