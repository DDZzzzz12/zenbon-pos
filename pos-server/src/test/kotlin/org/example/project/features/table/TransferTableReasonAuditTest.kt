package org.example.project.features.table

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("testdb")
@DisplayName("Transfer table — the reason is written to the audit row in every case")
class TransferTableReasonAuditTest {
    private val deviceId = "transfer-table-audit-device"

    private fun TestDbScope.setup() {
        seed.shop()
        seed.manager(employeeNumber = "TTA_MGR", username = "tta_mgr")
        seed.cashier(employeeNumber = "TTA_C2", username = "tta_c2")
        seed.fiscalTerminal(deviceId = deviceId, clientId = "TERM-TTA")
    }

    private fun TestDbScope.auditNames() = sql.strings("SELECT entity_name FROM transaction_audit_log WHERE operation = 'TRANSFER_TABLE' ORDER BY id")

    @Test
    fun `reassigning a session to another waiter records the reason`() =
        testDbApp(setupData = { it.setup() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tta_mgr", deviceId = deviceId)
            val tws = db.seed.tableWithSession("TTA1")

            val response =
                client.post("/api/tables/${tws.tableId}/transfer") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(RTableDto.TransferTableRequestDto(tws.tableId, "TTA_C2", "Kellnerwechsel"))
                }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(db.auditNames().any { it?.contains("Kellnerwechsel") == true }, db.auditNames().toString())
            val after = db.sql.strings("SELECT after_state FROM transaction_audit_log WHERE operation = 'TRANSFER_TABLE'").single()
            val json = Json.parseToJsonElement(requireNotNull(after) { "after_state is empty" }).jsonObject
            assertEquals("true", json["success"]?.jsonPrimitive?.content, after)
        }

    @Test
    fun `moving a whole session to a free table records the reason`() =
        testDbApp(setupData = { it.setup() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tta_mgr", deviceId = deviceId)
            val tws = db.seed.tableWithSession("TTA2")
            val free = db.seed.table("TTA2_FREE")

            val response =
                client.post("/api/tables/${tws.tableId}/transfer") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(RTableDto.TransferTableRequestDto(free.id, "TTA_C2", "Gast hat Platz gewechselt"))
                }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(db.auditNames().any { it?.contains("Gast hat Platz gewechselt") == true }, db.auditNames().toString())
        }
}
