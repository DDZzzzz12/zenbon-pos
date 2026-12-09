package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.orderItemInSession
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A session with no OPEN item carries no unpaid business and is ended — one rule for every path. On TestDb. */
@Tag("testdb")
class SessionClosingRuleTest {
    private lateinit var db: TestDbScope
    private lateinit var repo: TableSessionLifecycle

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        repo = db.seed.repository()
    }

    @AfterEach
    fun teardown() = db.close()

    /** [block] in one write transaction of the engine, as the lifecycle's callers run it. */
    private fun <T> inTransaction(block: () -> T): T = runBlocking { db.engine.transactor.run(write = true, block = block) }

    private fun completed(sessionId: Long): Boolean =
        db.sql
            .rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId)
            .single()
            .bool("completed")

    @Test
    fun `an item-less session is completed and its table freed`() {
        val tws = db.seed.tableWithSession("SCR1")

        val closed = inTransaction { repo.completeIfNoOpenItems(tws.sessionId) }

        assertNotNull(closed)
        assertTrue(completed(tws.sessionId))
        assertEquals(TableStatus.FREE.name, db.sql.string("SELECT table_status FROM r_table WHERE table_id = ?", tws.tableId))
    }

    @Test
    fun `paid and cancelled lines do not keep a session open`() {
        val tws = db.seed.tableWithSession("SCR2")
        db.seed.orderItemInSession(tws.sessionId, ItemStatus.PAID)
        db.seed.orderItemInSession(tws.sessionId, ItemStatus.CANCELLED)

        assertNotNull(inTransaction { repo.completeIfNoOpenItems(tws.sessionId) })
    }

    @Test
    fun `an OPEN item keeps the session open`() {
        val tws = db.seed.tableWithSession("SCR3")
        db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)

        assertNull(inTransaction { repo.completeIfNoOpenItems(tws.sessionId) })
        assertFalse(completed(tws.sessionId))
    }

    @Test
    fun `an already completed session is left alone`() {
        val tws = db.seed.tableWithSession("SCR4")
        inTransaction { repo.complete(tws.sessionId) }

        assertNull(inTransaction { repo.completeIfNoOpenItems(tws.sessionId) })
    }
}
