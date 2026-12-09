package org.example.project.service

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.table.data.service.TableSessionServiceImpl
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.services.currentSessionId
import org.example.project.testutils.seed.services.tableSessionLifecycle
import org.example.project.testutils.seed.services.tableSessionResponses
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Spec 2026-09-14 §4.2: whatever path forgets TableSessionOwnerPolicy, starting a session for a terminal
 * account is refused; reusing an active session is not a start; the repair job leaves a terminal-owned
 * stranded session alone instead of rolling back. On TestDb.
 */
@Tag("testdb")
class TableSessionOwnerInvariantTest {
    private lateinit var db: TestDbScope
    private val lifecycle by lazy { db.tableSessionLifecycle() }
    private val tables get() = db.seed.repository<RTableRepository>()
    private val employees get() = db.seed.repository<EmployeeRepository>()

    private fun activeSessions(tableId: Long): Long = db.sql.long("SELECT COUNT(*) FROM table_session WHERE table_id = ? AND completed = false", tableId)

    private fun sessionCompleted(sessionId: Long): Boolean =
        db.sql
            .rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId)
            .single()
            .bool("completed")

    @Test
    fun `a new session is never started for a terminal account`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val terminal = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "INV_FREE")

            val thrown =
                runCatching {
                    db.seed.write {
                        lifecycle.getOrCreate(tables.findById(table.id)!!, employees.getEmployeeById(terminal.id)!!)
                    }
                }.exceptionOrNull()

            assertIs<IllegalStateException>(thrown)
            val active = activeSessions(table.id)
            assertEquals(0L, active, "a refused start must leave the table without a session")
        }

    @Test
    fun `an active session is reused for a terminal account`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val terminal = db.seed.terminalDeviceEmployee()
            val tws = db.seed.tableWithSession(tableNumber = "INV_OPEN")

            val (created, sessionId) =
                db.seed.write {
                    val result = lifecycle.getOrCreate(tables.findById(tws.tableId)!!, employees.getEmployeeById(terminal.id)!!)
                    result.first to result.second.id
                }

            assertFalse(created)
            assertEquals(tws.sessionId, sessionId)
        }

    @Test
    fun `repair skips a stranded session owned by a terminal account and repairs the rest`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val terminal = db.seed.terminalDeviceEmployee()
            val terminalTable = db.seed.table(tableNumber = "INV_REP_T")
            val personTws = db.seed.tableWithSession(tableNumber = "INV_REP_P")
            val category = db.seed.category(name = "INV_Cat")
            val product = db.seed.product(category.id, name = "INV_Prod", productNumber = "INV_P")
            val vat = db.seed.defaultVatRates().first()

            // Two corrupt tables of the kind the repair exists for: each still points at a COMPLETED session
            // holding an OPEN item. The terminal-owned one is opened through the session repository directly,
            // because the invariant under test stops getOrCreateSession from producing it at all; the completed flag
            // is set on the row alone, as the entity assignment did.
            val terminalSessionId = db.seed.openSession(terminalTable.id, terminal.id)
            val personSessionId = personTws.sessionId
            listOf(terminalSessionId, personSessionId).forEach { sessionId ->
                db.seed.orderItem(sessionId, product.id, "9.99", vat, ItemStatus.OPEN)
                check(db.seed.rows.update("table_session", mapOf("completed" to true), mapOf("table_session_id" to sessionId)) == 1L)
            }

            val result =
                TableSessionServiceImpl(
                    sessions = db.seed.repository(),
                    tables = db.seed.repository(),
                    orderItems = db.seed.repository(),
                    employees = db.seed.repository(),
                    lifecycle = db.tableSessionLifecycle(),
                    customers = db.seed.repository(),
                    addresses = db.seed.repository(),
                    responses = db.tableSessionResponses(),
                    tx = db.engine.transactor,
                ).repairCompletedButCurrentSessions()

            assertEquals(1, result.reopenedSessions, "only the person-owned session is re-opened")
            assertEquals(1, result.movedOpenItems, "the one OPEN item on the person-owned session is moved")
            assertEquals(0, result.clearedDanglingPointers, "the terminal-owned table is skipped, not treated as an empty dangling pointer")
            val terminalCurrent = checkNotNull(db.currentSessionId(terminalTable.id))
            assertEquals(terminalSessionId, terminalCurrent, "the terminal-owned table is left as it was")
            assertTrue(sessionCompleted(terminalCurrent))

            val personCurrent = checkNotNull(db.currentSessionId(personTws.tableId))
            assertNotEquals(personSessionId, personCurrent, "the person-owned table got a fresh session")
            assertFalse(sessionCompleted(personCurrent))
        }
}
