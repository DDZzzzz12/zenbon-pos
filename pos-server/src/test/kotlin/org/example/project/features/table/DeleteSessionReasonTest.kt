package org.example.project.features.table

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@Tag("testdb")
@DisplayName("Delete table session — a reason is required and reaches the cancellations")
class DeleteSessionReasonTest {
    private val deviceId = "delete-session-reason-device"

    private fun TestDbScope.setup() {
        seed.admin()
        seed.setTseMode(TseMode.SIMULATION)
        seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-DSR")
    }

    @Test
    fun `deleting a session without a reason is 400 and keeps the session`() =
        testDbApp(setupData = { it.setup() }) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val tws = db.seed.tableWithSession("DSR1")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)

            val response = client.delete("/api/tables/${tws.tableId}/session") { bearerAuth(admin) }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            val completed =
                db.sql
                    .rows("SELECT completed FROM table_session WHERE table_session_id = ?", tws.sessionId)
                    .single()
                    .bool("completed")
            assertFalse(completed, "the session must stay open")
        }

    @Test
    fun `deleting a session with a blank reason is 400`() =
        testDbApp(setupData = { it.setup() }) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val tws = db.seed.tableWithSession("DSR2")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)

            val response = client.delete("/api/tables/${tws.tableId}/session?reason=%20%20") { bearerAuth(admin) }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        }

    @Test
    fun `the reason reaches the cancelled items and the fallback text is gone`() =
        testDbApp(setupData = { it.setup() }) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val tws = db.seed.tableWithSession("DSR3")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)

            val response =
                client.delete("/api/tables/${tws.tableId}/session?reason=Falscher%20Tisch") { bearerAuth(admin) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf<String?>("Falscher Tisch"), db.sql.strings("SELECT reason FROM cancellation ORDER BY id"))
        }
}
