package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.table.mapper.toCardRef
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [TableStatusCards.card], field by field except `timestamp`: an occupied table with `0.10 + 0.20` open (and a paid
 * line that must not count), a free table, a training session, and the open amount, which counts the current
 * session's OPEN lines only (PAID and CANCELLED excluded), at two decimals, and is null when nothing is open. The
 * expected cards are the ones the entity builder `createTableStatusUpdateDto` produced before it was deleted. On TestDb.
 */
@Tag("testdb")
class TableStatusCardsTest {
    private fun TestDbScope.card(
        tableId: Long,
        status: TableStatus,
        withSession: Boolean,
        ownerless: UUID,
    ): NotificationDto.TableStatusUpdateDto {
        val tables = seed.repository<RTableRepository>()
        val sessions = seed.repository<TableSessionRepository>()
        val cards = TableStatusCards(tables, seed.repository())
        return runBlocking {
            engine.transactor.run {
                val session = tables.findById(tableId)!!.currentSession?.let { sessions.findById(it.id)!! }
                if (withSession && session != null) {
                    cards.card(tableId, status, session.employeeId, session.toCardRef())
                } else {
                    cards.card(tableId, status, ownerless, session = null)
                }
            }
        }.copy(timestamp = "")
    }

    /** A line of [price] in [sessionId] with [status]. */
    private fun TestDbScope.line(
        sessionId: Long,
        price: String,
        status: ItemStatus,
    ) {
        seed.orderItemInSession(sessionId, status, price = price)
    }

    private fun TestDbScope.expected(
        tableId: Long,
        tableNumber: String,
        status: TableStatus,
        owner: EmployeeRecord,
        sessionId: Long? = null,
        openAmount: String? = null,
    ): NotificationDto.TableStatusUpdateDto {
        val session = sessionId?.let { sql.rows("SELECT start_time, is_training FROM table_session WHERE table_session_id = ?", it).single() }
        return NotificationDto.TableStatusUpdateDto(
            timestamp = "",
            tableId = tableId,
            tableNumber = tableNumber,
            status = status.toString(),
            sessionId = sessionId,
            sessionStartTime = session?.let { it["start_time"].asLocalDateTime().toString() },
            employeeId = owner.id.toString(),
            employeeNumber = owner.employeeNumber,
            isTraining = session?.let { it.bool("is_training") } ?: false,
            openAmount = openAmount,
        )
    }

    /** A table whose session (owned by [owner]) holds [items] (price to status); returns the table's id. */
    private fun TestDbScope.seeded(
        number: String,
        owner: EmployeeRecord,
        items: List<Pair<String, ItemStatus>>,
    ): Long {
        val table = seed.table(number)
        val session = seed.openSession(table.id, owner.id, owner.trainingMode)
        items.forEach { (price, status) -> line(session, price, status) }
        return table.id
    }

    private fun TestDbScope.openAmountOf(
        items: List<Pair<String, ItemStatus>>,
        suffix: String,
    ): String? {
        val owner = seed.cashier(employeeNumber = "TSC_OA$suffix", username = "tsc_oa$suffix")
        val tableId = seeded("TSC_OA$suffix", owner, items)
        return card(tableId, TableStatus.OCCUPIED, withSession = true, ownerless = owner.id).openAmount
    }

    @Test
    fun `cards name the table, its owner, its session and its open amount`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val owner = db.seed.cashier(employeeNumber = "TSC_OWN", username = "tsc_own")

            val occupied = db.seed.table("TSC_OCC")
            val session = db.seed.openSession(occupied.id, owner.id)
            db.line(session, "0.10", ItemStatus.OPEN)
            db.line(session, "0.20", ItemStatus.OPEN)
            db.line(session, "3.00", ItemStatus.PAID)

            val free = db.seed.table("TSC_FREE")

            val trainee = db.seed.employee(EmployeeRole.CASHIER, "TSC_TRN", "tsc_trn", trainingMode = true)
            val training = db.seed.table("TSC_TRN")
            val trainingSession = db.seed.openSession(training.id, trainee.id, trainee.trainingMode)

            val ownerId = owner.id
            assertEquals(
                db.expected(occupied.id, "TSC_OCC", TableStatus.OCCUPIED, owner, session, openAmount = "0.30"),
                db.card(occupied.id, TableStatus.OCCUPIED, withSession = true, ownerless = ownerId),
            )
            assertEquals(
                db.expected(free.id, "TSC_FREE", TableStatus.FREE, owner),
                db.card(free.id, TableStatus.FREE, withSession = false, ownerless = ownerId),
            )
            val trainingCard = db.card(training.id, TableStatus.OCCUPIED, withSession = true, ownerless = ownerId)
            assertEquals(true, trainingCard.isTraining)
            assertEquals(db.expected(training.id, "TSC_TRN", TableStatus.OCCUPIED, trainee, trainingSession), trainingCard)
            // The occupied table's card without naming its session still carries the session's open amount.
            assertEquals(
                db.expected(occupied.id, "TSC_OCC", TableStatus.OCCUPIED, owner, openAmount = "0.30"),
                db.card(occupied.id, TableStatus.OCCUPIED, withSession = false, ownerless = ownerId),
            )
        }

    @Test
    fun `the open amount sums only OPEN lines, at two decimals`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val items =
                listOf(
                    "10.00" to ItemStatus.OPEN,
                    "5.50" to ItemStatus.OPEN,
                    "3.00" to ItemStatus.PAID,
                    "2.00" to ItemStatus.CANCELLED,
                )
            assertEquals("15.50", db.openAmountOf(items, "1"))
        }

    @Test
    fun `the open amount is null when no OPEN line remains`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            assertNull(db.openAmountOf(listOf("7.00" to ItemStatus.PAID, "4.00" to ItemStatus.CANCELLED), "2"))
        }

    @Test
    fun `the open amount is null for a session with no lines`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            assertNull(db.openAmountOf(emptyList(), "3"))
        }
}
