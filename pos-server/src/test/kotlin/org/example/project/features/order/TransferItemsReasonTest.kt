package org.example.project.features.order

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.dto.ApiResponseDto
import org.example.project.core.domain.dto.auth.AuthDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** On TestDb (step 5 S4e): seeded through the repositories, read with plain SQL. */
@Tag("testdb")
@DisplayName("Transfer items — a reason is required and persisted")
class TransferItemsReasonTest {
    private val deviceId = "transfer-reason-device"
    private val parked = mutableListOf<String>()

    @AfterEach
    fun removeParkedRequests() {
        parked.forEach { TemporarySessionStore.removeRequest(it) }
        parked.clear()
    }

    private fun body(
        itemId: Long,
        targetTableId: Long,
        reason: String?,
    ): TextContent {
        val reasonJson = if (reason == null) "" else ""","reason":"$reason""""
        return TextContent(
            """{"itemIds":[$itemId],"targetTableId":$targetTableId$reasonJson}""",
            ContentType.Application.Json,
        )
    }

    private fun TestDbScope.transferRows(): List<String?> = sql.strings("SELECT reason FROM item_transfer ORDER BY id")

    /** An admin, SIMULATION, the fiscal till [clientId], and a cashier `cashier` when [cashierNumber] is given. */
    private fun TestDbScope.base(
        clientId: String,
        cashierNumber: String? = null,
    ) {
        seed.admin()
        cashierNumber?.let { seed.cashier(employeeNumber = it, username = "cashier") }
        seed.setTseMode(TseMode.SIMULATION)
        seed.fiscalTerminal(deviceId, clientId)
    }

    @Test
    fun `a transfer without a reason is refused with 400 and moves nothing`() =
        testDbApp(setupData = { it.base("TER-TR1") }) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val source = db.seed.tableWithSession("TR1_A")
            val target = db.seed.table("TR1_B")
            val item = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)

            val response =
                client.post("/api/items/transfer/${source.tableId}") {
                    bearerAuth(admin)
                    setBody(body(item, target.id, reason = null))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(emptyList(), db.transferRows(), "no transfer may be recorded")
            assertEquals(source.sessionId, db.sql.long("SELECT table_session_id FROM t_order_item WHERE id = ?", item))
        }

    @Test
    fun `a transfer with a reason stores it on the item_transfer row`() =
        testDbApp(setupData = { it.base("TER-TR2") }) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val source = db.seed.tableWithSession("TR2_A")
            val target = db.seed.table("TR2_B")
            val item = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)

            val response =
                client.post("/api/items/transfer/${source.tableId}") {
                    bearerAuth(admin)
                    setBody(body(item, target.id, reason = "Gast hat Platz gewechselt"))
                }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf<String?>("Gast hat Platz gewechselt"), db.transferRows())
        }

    @Test
    fun `a transfer that needs approval is refused before parking when the reason is missing`() =
        testDbApp(setupData = { it.base("TER-TR3", cashierNumber = "CSH-TR3") }) { client, db ->
            val cashier = TestAuthHelper.loginAs(client, "cashier", deviceId = deviceId)
            val source = db.seed.tableWithSession("TR3_A")
            val target = db.seed.table("TR3_B")
            val item = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)

            val response =
                client.post("/api/items/transfer/${source.tableId}") {
                    bearerAuth(cashier)
                    setBody(body(item, target.id, reason = null))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        }

    @Test
    fun `the parked approval request shows the reason to the manager`() =
        testDbApp(setupData = { it.base("TER-TR4", cashierNumber = "CSH-TR4") }) { client, db ->
            val cashier = TestAuthHelper.loginAs(client, "cashier", deviceId = deviceId)
            val source = db.seed.tableWithSession("TR4_A")
            val target = db.seed.table("TR4_B")
            val item = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)

            val deferred =
                client.post("/api/items/transfer/${source.tableId}") {
                    bearerAuth(cashier)
                    setBody(body(item, target.id, reason = "Kellnerwechsel"))
                }
            assertEquals(HttpStatusCode.Accepted, deferred.status, deferred.bodyAsText())
            val requestId =
                testJson
                    .decodeFromString<ApiResponseDto.SuccessResponse<AuthDto.ApprovalRequestDto>>(deferred.bodyAsText())
                    .data!!
                    .requestId
            parked += requestId

            val admin = TestAuthHelper.loginAsAdmin(client)
            val pending = client.get("/api/auth/approvals/pending") { bearerAuth(admin) }
            val listed =
                testJson
                    .decodeFromString<List<AuthDto.ApprovalRequestDto>>(pending.bodyAsText())
                    .single { it.requestId == requestId }
            assertEquals("Kellnerwechsel", listed.details["reason"], listed.details.toString())
        }
}
