package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.fiscal.orderRow
import org.example.project.testutils.seed.routes.completedButCurrent
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.tableRecord
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Tests for the one-off admin repair endpoint that heals tables referencing a
 * completed table session (Policy A — re-open onto a fresh session when OPEN
 * items exist, otherwise clear the dangling pointer).
 */
@DisplayName("POST /api/tables/repair-completed-sessions")
@Tag("testdb")
class SessionRepairRoutesTest {
    @Nested
    @DisplayName("Policy A — re-open onto a fresh session")
    inner class ReopenWithOpenItems {
        @Test
        fun `moves OPEN items to a new active session and preserves the completed session`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val vats = db.seed.defaultVatRates()
                    val categoryId = db.seed.category().id
                    val product = db.seed.createProduct(categoryId = categoryId)
                    val tws = db.seed.tableWithSession("T1")
                    val owner = db.seed.employeeByUsername("tbl_T1").id
                    val vat = vats.first()

                    // Seed one OPEN order + item on the (soon to be completed) session.
                    val order = db.seed.orderRow("ORD-REPAIR-1", owner, tws.sessionId, currentTimeStamp(), "9.9900")
                    db.seed.orderLine(tws.sessionId, product.id, vat, unitPrice = "9.9900", orderId = order)

                    // Corrupt state: session completed but table still OCCUPIED + pointing at it.
                    db.seed.completedButCurrent(tws.tableId, tws.sessionId, TableStatus.OCCUPIED)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)

                val response = client.post("/api/tables/repair-completed-sessions") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.bodyAsText().filterNot { it.isWhitespace() }
                assertTrue(body.contains("\"reopenedSessions\":1"), "expected one reopened session, got: $body")
                assertTrue(body.contains("\"movedOpenItems\":1"), "expected one moved item, got: $body")

                // Verify structural state after repair.
                assertEquals(true, sessionCompleted(db, 1L), "old session must stay completed")

                val table = tableOfSession(db, 1L)
                val newSession = table.currentSession
                assertNotEquals(null, newSession, "table must have a fresh currentSession")
                assertNotEquals(1L, newSession!!.id, "currentSession must be a NEW session")
                assertEquals(false, sessionCompleted(db, newSession.id), "new session must be active")
                assertEquals(TableStatus.OCCUPIED, table.tableStatus)

                // The OPEN item and its parent order must now belong to the new session.
                val item = itemRow(db, 1L)
                assertEquals(newSession.id, item["table_session_id"], "item moved to new session")
                assertEquals(newSession.id, orderSession(db, item["orders_id"] as Long), "order moved to new session")
                assertEquals(ItemStatus.OPEN.name, item["item_status"])
            }

        @Test
        fun `the repair moves an order's session with its lines`() {
            // Ids filled in setupData: (order with OPEN lines, PAID-only order, open plain, open transferred, paid line).
            var ids = listOf<Long>()
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val vat = db.seed.defaultVatRates().first()
                    val product = db.seed.createProduct(categoryId = db.seed.category().id)
                    val tws = db.seed.tableWithSession("T1")
                    val owner = db.seed.employeeByUsername("tbl_T1").id

                    fun order(number: String) = db.seed.orderRow(number, owner, tws.sessionId, currentTimeStamp(), "9.9900")

                    fun line(
                        order: Long,
                        status: ItemStatus,
                        transferred: Boolean = false,
                    ): Long {
                        val id = db.seed.orderLine(tws.sessionId, product.id, vat, unitPrice = "9.9900", status = status, orderId = order)
                        if (transferred) db.seed.rows.update("t_order_item", mapOf("transferred" to true), mapOf("id" to id))
                        return id
                    }
                    val mixed = order("ORD-REPAIR-MIXED")
                    val paidOnly = order("ORD-REPAIR-PAID")
                    val openPlain = line(mixed, ItemStatus.OPEN)
                    val paid = line(mixed, ItemStatus.PAID)
                    val openTransferred = line(mixed, ItemStatus.OPEN, transferred = true)
                    line(paidOnly, ItemStatus.PAID)
                    db.seed.completedButCurrent(tws.tableId, tws.sessionId, TableStatus.OCCUPIED)
                    ids = listOf(mixed, paidOnly, openPlain, openTransferred, paid)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)

                val response = client.post("/api/tables/repair-completed-sessions") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
                assertTrue(response.bodyAsText().filterNot { it.isWhitespace() }.contains("\"movedOpenItems\":2"))

                val (mixed, paidOnly, openPlain, openTransferred, paid) = ids
                val old = 1L
                val fresh = tableOfSession(db, old).currentSession!!.id
                assertNotEquals(old, fresh)
                assertEquals(fresh, orderSession(db, mixed), "the order with OPEN lines moved")
                assertEquals(old, orderSession(db, paidOnly), "a PAID-only order stays")
                assertEquals(fresh, itemRow(db, openPlain)["table_session_id"])
                assertEquals(fresh, itemRow(db, openTransferred)["table_session_id"])
                assertEquals(old, itemRow(db, paid)["table_session_id"], "a PAID line stays on the old session")
                assertEquals(false, itemRow(db, openPlain)["transferred"], "the repair leaves the transferred flag")
                assertEquals(true, itemRow(db, openTransferred)["transferred"], "the repair leaves the transferred flag")
            }
        }
    }

    @Nested
    @DisplayName("Policy A — clear dangling pointer (no OPEN items)")
    inner class ClearDanglingPointer {
        @Test
        fun `clears the pointer and frees the table when the completed session has no OPEN items`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val tws = db.seed.tableWithSession("T1")
                    // Corrupt state (FREE-but-dangling variant left by the old ZBon heal):
                    // session completed, no OPEN items, table still points at it.
                    db.seed.completedButCurrent(tws.tableId, tws.sessionId, TableStatus.FREE)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)

                val response = client.post("/api/tables/repair-completed-sessions") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.bodyAsText().filterNot { it.isWhitespace() }
                assertTrue(body.contains("\"clearedDanglingPointers\":1"), "expected one cleared pointer, got: $body")

                val table = tableOfSession(db, 1L)
                assertEquals(null, table.currentSession, "dangling pointer must be cleared")
                assertEquals(TableStatus.FREE, table.tableStatus)
            }
    }

    @Nested
    @DisplayName("Idempotency")
    inner class Idempotency {
        @Test
        fun `second run against clean data is a no-op`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val tws = db.seed.tableWithSession("T1")
                    db.seed.completedButCurrent(tws.tableId, tws.sessionId, TableStatus.FREE)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)

                val first = client.post("/api/tables/repair-completed-sessions") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, first.status)
                assertTrue(first.bodyAsText().filterNot { it.isWhitespace() }.contains("\"clearedDanglingPointers\":1"))

                val second = client.post("/api/tables/repair-completed-sessions") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, second.status)
                val body = second.bodyAsText().filterNot { it.isWhitespace() }
                assertTrue(body.contains("\"clearedDanglingPointers\":0"), "second run must be a no-op, got: $body")
                assertTrue(body.contains("\"reopenedSessions\":0"), "second run must be a no-op, got: $body")
                assertTrue(body.contains("\"movedOpenItems\":0"), "second run must be a no-op, got: $body")
            }
    }

    private fun sessionCompleted(
        db: TestDbScope,
        sessionId: Long,
    ): Boolean = db.sql.rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId).single()["completed"] as Boolean

    private fun tableOfSession(
        db: TestDbScope,
        sessionId: Long,
    ) = db.seed.tableRecord(db.sql.long("SELECT table_id FROM table_session WHERE table_session_id = ?", sessionId))

    private fun orderSession(
        db: TestDbScope,
        orderId: Long,
    ): Long = db.sql.long("SELECT table_session_id FROM t_order WHERE id = ?", orderId)

    private fun itemRow(
        db: TestDbScope,
        itemId: Long,
    ) = db.sql.rows("SELECT table_session_id, orders_id, item_status, transferred FROM t_order_item WHERE id = ?", itemId).single()
}
