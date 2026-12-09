package org.example.project.features.terminal

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.SendChannel
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A `terminal_session_terminated` push must leave only after the change it announces has committed
 * (slice D decision 8): a device that reacts to it at once re-reads its terminal, and must find the
 * new role, the deactivation or the revoked binding, never the old row.
 *
 * The device's SSE channel reads the terminal in a NEW transaction on ANOTHER thread at the moment
 * the push is enqueued (a plain JDBC read on its own connection), while the request that pushes is still blocked inside
 * the send. A push sent before the commit would read the old committed row there. On TestDb.
 */
@Tag("testdb")
class TerminalSessionPushAfterCommitTest {
    @BeforeEach
    fun resetNotificationState() {
        NotificationHub.resetForTest()
    }

    @Test
    fun `the role-change push sees the new role committed`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.provisionTerminal(token)
            val deviceId = "dev-PUSH-ROLE"
            client.pairDevice(id, deviceId, token)

            val seen =
                client.observePushes(db.sql, deviceId) {
                    val response =
                        put("/api/v1/terminals/$id") {
                            bearerAuth(token)
                            setBody(TextContent("""{"role":"ORDER_STATION"}""", ContentType.Application.Json))
                        }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                }

            seen.rowsAt("ROLE_CHANGED").forEach { row -> assertEquals("ORDER_STATION", row["role"]) }
        }

    @Test
    fun `the deactivation push sees the terminal inactive`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.provisionTerminal(token)
            val deviceId = "dev-PUSH-DEACTIVATE"
            client.pairDevice(id, deviceId, token)

            val seen =
                client.observePushes(db.sql, deviceId) {
                    val response = delete("/api/v1/terminals/$id") { bearerAuth(token) }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                }

            seen.rowsAt("DEACTIVATED").forEach { row -> assertFalse(row["is_active"] as Boolean) }
        }

    @Test
    fun `the revocation push sees the binding gone`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.provisionTerminal(token)
            val deviceId = "dev-PUSH-REVOKE"
            client.pairDevice(id, deviceId, token)

            val seen =
                client.observePushes(db.sql, deviceId) {
                    val response = post("/api/v1/terminals/$id/revoke") { bearerAuth(token) }
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                }

            seen.rowsAt("REVOKED").forEach { row -> assertNull(row["device_id"]) }
        }
}

/** One push, with the terminal row as another thread's fresh transaction read it while the push was being sent. */
private class ObservedPush(
    val reason: String,
    val row: Map<String, Any?>?,
)

/** The terminal rows read at each [reason] push; fails unless there was at least one, and each row exists. */
private fun List<ObservedPush>.rowsAt(reason: String): List<Map<String, Any?>> {
    val pushes = filter { it.reason == reason }
    assertTrue(pushes.isNotEmpty(), "no $reason push was sent; saw ${map { it.reason }}")
    return pushes.map { assertNotNull(it.row, "terminal row missing at the $reason push") }
}

/**
 * Registers [deviceId]'s SSE connection with a channel that reads the terminal at enqueue time,
 * runs [action], and returns every `terminal_session_terminated` push it saw.
 */
private suspend fun HttpClient.observePushes(
    sql: TestSql,
    deviceId: String,
    action: suspend HttpClient.() -> Unit,
): List<ObservedPush> {
    val reader = Executors.newSingleThreadExecutor()
    val seen = CopyOnWriteArrayList<ObservedPush>()
    val channel =
        ReadingAtSendChannel(Channel(Channel.UNLIMITED)) { frame ->
            val message = (frame as? OutgoingFrame.Event)?.event?.message as? NotificationDto.TerminalSessionTerminatedDto
            if (message != null) {
                val terminalId = message.terminalId.toLong()
                val row =
                    reader
                        .submit<Map<String, Any?>?> {
                            sql.rows("SELECT role, is_active, device_id FROM terminals WHERE id = ?", terminalId).singleOrNull()
                        }.get(10, TimeUnit.SECONDS)
                seen += ObservedPush(message.reason, row)
            }
        }
    val connId = NotificationHub.addSseConnection("push-after-commit", "admin-1", deviceId, channel)
    try {
        action()
    } finally {
        NotificationHub.removeConnection(connId)
        reader.shutdownNow()
    }
    return seen
}

/** A [SendChannel] that runs [beforeSend] synchronously, on the sender's thread, before each `trySend`. */
private class ReadingAtSendChannel(
    private val delegate: Channel<OutgoingFrame>,
    private val beforeSend: (OutgoingFrame) -> Unit,
) : SendChannel<OutgoingFrame> by delegate {
    override fun trySend(element: OutgoingFrame): ChannelResult<Unit> {
        beforeSend(element)
        return delegate.trySend(element)
    }

    override suspend fun send(element: OutgoingFrame) {
        beforeSend(element)
        delegate.send(element)
    }
}

/** Provisions a CASHIER terminal through the real route and returns its database id. */
private suspend fun HttpClient.provisionTerminal(token: String): String =
    post("/api/v1/terminals") {
        bearerAuth(token)
        setBody(TextContent("""{"name":"Push","role":"CASHIER"}""", ContentType.Application.Json))
    }.bodyAsText()
        .let { Regex(""""id":\s*(\d+)""").find(it)!!.groupValues[1] }

/** Mints a pairing code for [terminalId] and redeems it as [deviceId] would, binding the device. */
private suspend fun HttpClient.pairDevice(
    terminalId: String,
    deviceId: String,
    token: String,
) {
    val code =
        post("/api/v1/terminals/$terminalId/pairing-code") {
            bearerAuth(token)
        }.bodyAsText()
            .let { Regex(""""code":\s*"(\d{6})"""").find(it)!!.groupValues[1] }
    val response =
        post("/api/v1/terminals/pair") {
            setBody(TextContent("""{"code":"$code","deviceId":"$deviceId"}""", ContentType.Application.Json))
        }
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
}
