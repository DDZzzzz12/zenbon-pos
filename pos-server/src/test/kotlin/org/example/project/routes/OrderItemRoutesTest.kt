package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.http.*
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.routes.endTableSession
import org.example.project.testutils.seed.tableRecord
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@DisplayName("Order Item Routes")
@Tag("testdb")
class OrderItemRoutesTest {
    @Nested
    @DisplayName("GET /api/items/session/{sessionId}")
    inner class GetItemsBySession {
        @Test
        fun `returns 200 for valid session`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.tableWithSession("T1")
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/items/session/1") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 400 for invalid session ID`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/items/session/invalid") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 400 for negative session ID`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/items/session/-1") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `supports status filter query param`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.tableWithSession("T1")
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/items/session/1?status=OPEN") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response = client.get("/api/items/session/1")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("GET /api/items/cancellations")
    inner class GetCancellations {
        @Test
        fun `returns 200 with valid date range for manager`() =
            testDbApp(
                setupData = { db -> db.seed.manager() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                val response =
                    client.get("/api/items/cancellations?startDate=2026-01-01T00:00:00&endDate=2026-12-31T23:59:59") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 400 when dates missing`() =
            testDbApp(
                setupData = { db -> db.seed.manager() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                val response =
                    client.get("/api/items/cancellations") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response = client.get("/api/items/cancellations?startDate=2026-01-01&endDate=2026-12-31")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("TableSession.end() — dangling pointer invariant")
    inner class EndClearsDanglingPointer {
        @Test
        fun `end clears dangling table pointer even when table is not OCCUPIED`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val tws = db.seed.tableWithSession("T1")
                    // Simulate a table that lost OCCUPIED status but still references the session
                    db.seed.rows.update("r_table", mapOf("table_status" to TableStatus.FREE), mapOf("table_id" to tws.tableId))
                    // currentSession still points at the session (dangling precondition); `TableSession.end()`'s SQL twin
                    db.seed.endTableSession(tws.sessionId)
                    // Invariant: a completed session must not remain a table's currentSession
                    assertEquals(null, db.seed.tableRecord(tws.tableId).currentSession)
                    assertEquals(
                        true,
                        db.sql
                            .rows("SELECT completed FROM table_session WHERE table_session_id = ?", tws.sessionId)
                            .single()
                            .boolOrNull("completed"),
                    )
                },
            ) { _, db -> }
    }

    @Nested
    @DisplayName("cancel items — completed session guard")
    inner class CancelOnCompletedSession {
        private val deviceId = "cancel-completed-session-device"

        @Test
        fun `returns 409 when cancelling items on a completed-but-current session`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val tws = db.seed.tableWithSession("T1")
                    db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-CANCEL-COMPLETED")
                    // Simulate the corrupt state: session completed but table still
                    // OCCUPIED and pointing at it.
                    db.seed.rows.update(
                        "table_session",
                        mapOf("completed" to true, "end_time" to currentTimeStamp()),
                        mapOf("table_session_id" to tws.sessionId),
                    )
                    db.seed.rows.update(
                        "r_table",
                        mapOf("table_status" to TableStatus.OCCUPIED, "current_table_session_id" to tws.sessionId),
                        mapOf("table_id" to tws.tableId),
                    )
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
                val response =
                    client.post("/api/items/cancel/1") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody("""{"itemIds":[1],"reason":"Falscher Artikel erfasst"}""")
                    }
                assertEquals(HttpStatusCode.Conflict, response.status)
            }
    }
}
