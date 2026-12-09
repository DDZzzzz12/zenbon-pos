package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.loginAsAuditor
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** HTTP contract of `GET /api/items/transfers?startDate=&endDate=` (the shop-wide audit view of item moves), fed by a real transfer. */
@Tag("testdb")
class ItemTransfersHttpTest {
    private val deviceId = "item-transfers-device"
    private val from = "2000-01-01T00:00:00"
    private val to = "2100-01-01T00:00:00"

    @Test
    fun `a transfer shows up in the range with its tables, direction and total`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.setTseMode(TseMode.SIMULATION)
            db.seed.fiscalTerminal(deviceId, "TER-ITR1")
        }) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val source = db.seed.tableWithSession("TR_A")
            val target = db.seed.table("TR_B")
            val item = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)
            val move = client.moveItem(admin, source.tableId, target.id, item)
            assertEquals(HttpStatusCode.OK, move.status, move.bodyAsText())

            val response = client.get("/api/items/transfers?startDate=$from&endDate=$to") { bearerAuth(admin) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val transfer =
                Json
                    .parseToJsonElement(response.bodyAsText())
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("TR_A", transfer.getValue("fromTableNumber").jsonPrimitive.content)
            assertEquals("TR_B", transfer.getValue("toTableNumber").jsonPrimitive.content)
            assertEquals("OUT", transfer.getValue("direction").jsonPrimitive.content)
            assertEquals("5.00", transfer.getValue("totalAmount").jsonPrimitive.content)
            assertEquals(1, transfer.getValue("items").jsonArray.size)

            val empty = client.get("/api/items/transfers?startDate=1990-01-01T00:00:00&endDate=1991-01-01T00:00:00") { bearerAuth(admin) }
            assertEquals(0, Json.parseToJsonElement(empty.bodyAsText()).jsonArray.size)
        }

    private suspend fun HttpClient.moveItem(
        token: String,
        sourceTable: Long,
        targetTable: Long,
        item: Long,
    ) = post("/api/items/transfer/$sourceTable") {
        bearerAuth(token)
        setBody(TextContent("""{"itemIds":[$item],"targetTableId":$targetTable,"reason":"Gast hat Platz gewechselt"}""", ContentType.Application.Json))
    }

    @Test
    fun `a missing or unparseable date is refused`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/items/transfers") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/items/transfers?startDate=$from") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/items/transfers?startDate=$from&endDate=") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/items/transfers?startDate=yesterday&endDate=$to") { bearerAuth(token) }.status)
        }

    @Test
    fun `the audit view needs a token and the audit-read capability`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.cashier()
        }) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            val auditor = client.loginAsAuditor(db, admin)
            val path = "/api/items/transfers?startDate=$from&endDate=$to"

            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            assertEquals(HttpStatusCode.Forbidden, client.get(path) { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.OK, client.get(path) { bearerAuth(auditor) }.status)
        }
}
