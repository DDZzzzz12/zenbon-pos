package org.example.project.features.table

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2026-09-18 e2e finding #3, plus the read-only GET (finding #4). On TestDb. */
@Tag("testdb")
class TableSessionLifecycleTest {
    private val deviceId = "table-lifecycle-device"
    private var tableId = 0L
    private var sessionId = 0L
    private var targetTableId = 0L
    private var virtualId = 0L

    private fun TestDbScope.setupBase() {
        seed.shop()
        // ShopConfigurationManager's cache is process-wide; rotation tests can leave round-robin ON for the next class.
        seed.setRoundRobinAssignment(false)
        seed.manager(employeeNumber = "TSL_MGR", username = "tsl_mgr")
        seed.fiscalTerminal(deviceId = deviceId, clientId = "TERM-TSL")
    }

    private fun TestDbScope.setupEmptySession() {
        setupBase()
        val tws = seed.tableWithSession("TSL1")
        tableId = tws.tableId
        sessionId = tws.sessionId
    }

    private fun TestDbScope.setupPaidOnlySession() {
        setupEmptySession()
        seed.orderItemInSession(sessionId, ItemStatus.PAID)
    }

    private fun TestDbScope.setupTransferPair() {
        setupEmptySession()
        seed.orderItemInSession(sessionId, ItemStatus.PAID)
        seed.orderItemInSession(sessionId, ItemStatus.OPEN)
        targetTableId = seed.tableWithSession("TSL2").tableId
    }

    private fun TestDbScope.setupFreeTable() {
        setupBase()
        tableId = seed.table("TSL_FREE").id
        virtualId = seed.table("TSL_QS", locationTypeId = WellKnownLocationTypes.QUICK_SALE).id
    }

    private fun TestDbScope.status(table: Long): String? = sql.string("SELECT table_status FROM r_table WHERE table_id = ?", table)

    private fun TestDbScope.currentSession(table: Long): Long? =
        sql.rows("SELECT current_table_session_id FROM r_table WHERE table_id = ?", table).single().longOrNull("current_table_session_id")

    private fun TestDbScope.completed(session: Long): Boolean =
        sql.rows("SELECT completed FROM table_session WHERE table_session_id = ?", session).single().bool("completed")

    private suspend fun transferTable(
        client: HttpClient,
        token: String,
        from: Long,
        to: Long,
        toEmployee: String,
    ): HttpResponse =
        client.post("/api/tables/$from/transfer") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(RTableDto.TransferTableRequestDto(targetTableId = to, targetEmployeeNumber = toEmployee, reason = "Test"))
        }

    @Test
    fun `deleting an item-less session completes it and frees the table`() =
        testDbApp(setupData = { it.setupEmptySession() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr", deviceId = deviceId)

            val response = client.delete("/api/tables/$tableId/session?reason=Test") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(TableStatus.FREE.name, db.status(tableId))
            assertNull(db.currentSession(tableId))
            assertTrue(db.completed(sessionId))
        }

    @Test
    fun `deleting a session whose lines are all paid closes it`() =
        testDbApp(setupData = { it.setupPaidOnlySession() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr", deviceId = deviceId)

            val response = client.delete("/api/tables/$tableId/session?reason=Test") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(db.completed(sessionId))
        }

    @Test
    fun `deleting when the table has no session is a 409, not a silent 200`() =
        testDbApp(setupData = { it.setupEmptySession() }) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr", deviceId = deviceId)
            client.delete("/api/tables/$tableId/session?reason=Test") { bearerAuth(token) }

            val second = client.delete("/api/tables/$tableId/session?reason=Test") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Conflict, second.status, second.bodyAsText())
            assertTrue(second.bodyAsText().contains("TABLE_HAS_NO_SESSION"))
        }

    @Test
    fun `moving a table with a paid round onto an occupied table closes the source`() =
        testDbApp(setupData = { it.setupTransferPair() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr", deviceId = deviceId)

            val response = transferTable(client, token, from = tableId, to = targetTableId, toEmployee = "TBL_TSL2")

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(db.completed(sessionId), "source kept a paid line and nothing open")
            assertEquals(TableStatus.FREE.name, db.status(tableId))
        }

    @Test
    fun `GET currentSession from a non-terminal caller never creates a session`() =
        testDbApp(setupData = { it.setupFreeTable() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr") // no deviceId → not a paired terminal

            val response = client.get("/api/tables/$tableId/currentSession") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("TABLE_HAS_NO_SESSION"))
            assertEquals(TableStatus.FREE.name, db.status(tableId))
        }

    @Test
    fun `GET currentSession from a paired terminal still opens the table (one-release legacy)`() =
        testDbApp(setupData = { it.setupFreeTable() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr", deviceId = deviceId)

            val response = client.get("/api/tables/$tableId/currentSession") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(TableStatus.OCCUPIED.name, db.status(tableId))
        }

    @Test
    fun `the legacy GET never opens the QUICK_SALE virtual table`() =
        testDbApp(setupData = { it.setupFreeTable() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tsl_mgr", deviceId = deviceId)

            val response = client.get("/api/tables/$virtualId/currentSession") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("TABLE_VIRTUAL_NOT_ORDERABLE"))
            assertEquals(TableStatus.FREE.name, db.status(virtualId))
        }
}
