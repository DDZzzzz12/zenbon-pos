package org.example.project.features.table

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.order.domain.repository.ItemTransferRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A table merge records its moved lines as one item transfer through the shared SQL insert. The `order_item_ids`
 * JSONB column must hold a JSON array, not a JSON string of it, so every reader decodes the ids: the record reads
 * (`bySession`, `between`) and the transfer-history route. On TestDb (step 5 S4c); on H2 the bridged insert needed
 * its own branch for this, which the Postgres engine does not take.
 */
@Tag("testdb")
@DisplayName("Table merge — the transfer's item ids are stored as a JSON array and read back by every reader")
class TableMergeTransferHistoryTest {
    private val deviceId = "table-merge-history-device"

    private fun TestDbScope.setup() {
        seed.shop()
        seed.manager(employeeNumber = "TMH_MGR", username = "tmh_mgr")
        seed.cashier(employeeNumber = "TMH_C2", username = "tmh_c2")
        seed.fiscalTerminal(deviceId = deviceId, clientId = "TERM-TMH")
    }

    @Test
    fun `a table merge stores the moved ids as a JSON array that every reader decodes`() {
        testDbApp(setupData = { it.setup() }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "tmh_mgr", deviceId = deviceId)
            val source = db.seed.tableWithSession("TMH_SRC")
            val target = db.seed.tableWithSession("TMH_TGT")
            val moved = List(2) { db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN) }

            val response =
                client.post("/api/tables/${source.tableId}/transfer") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(RTableDto.TransferTableRequestDto(target.tableId, "TMH_C2", "Tische zusammengelegt"))
                }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            val stored = db.sql.rows("SELECT jsonb_typeof(order_item_ids) AS kind, order_item_ids::text AS ids FROM item_transfer").single()
            assertEquals("array", stored["kind"], "the column holds a JSON array, not a JSON string")
            assertEquals(moved, Json.parseToJsonElement(stored["ids"] as String).jsonArray.map { it.jsonPrimitive.long })

            val transfers = db.seed.repository<ItemTransferRepository>()
            val tx = db.engine.transactor
            val bySession = runBlocking { tx.run { transfers.bySession(source.sessionId) } }
            assertEquals(listOf(moved), bySession.map { it.itemIds })
            val all = runBlocking { tx.run { transfers.between(WINDOW_START, WINDOW_END) } }
            assertEquals(listOf(moved), all.map { it.itemIds })

            val history = client.get("/api/items/transfers/${target.sessionId}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, history.status, history.bodyAsText())
            val historyIds =
                Json
                    .parseToJsonElement(history.bodyAsText())
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("items")
                    .jsonArray
                    .flatMap { line ->
                        line.jsonObject
                            .getValue("orderItemIds")
                            .jsonArray
                            .map { it.jsonPrimitive.long }
                    }
            assertEquals(moved, historyIds.sorted(), "the transfer-history route")
        }
    }

    private companion object {
        val WINDOW_START = LocalDateTime(2000, 1, 1, 0, 0)
        val WINDOW_END = LocalDateTime(2100, 1, 1, 0, 0)
    }
}
