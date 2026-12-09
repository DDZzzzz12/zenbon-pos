package org.example.project.features.order

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** On TestDb (step 5 S4e): seeded through the repositories, read with plain SQL. */
@Tag("testdb")
@DisplayName("Cancel items — a reason is required")
class CancelItemsReasonTest {
    private val deviceId = "cancel-reason-device"

    private fun json(body: String) = TextContent(body, ContentType.Application.Json)

    private fun setup(db: TestDbScope) {
        db.seed.admin()
        db.seed.setTseMode(TseMode.SIMULATION)
        db.seed.fiscalTerminal(deviceId, "TER-CIR")
    }

    @Test
    fun `cancelling without a reason is 400 and leaves the item open`() =
        testDbApp(setupData = ::setup) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val tws = db.seed.tableWithSession("CIR1")
            val item = db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)

            val response =
                client.post("/api/items/cancel/${tws.tableId}") {
                    bearerAuth(admin)
                    setBody(json("""{"itemIds":[$item]}"""))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(ItemStatus.OPEN.name, db.sql.string("SELECT item_status FROM t_order_item WHERE id = ?", item))
        }

    @Test
    fun `cancelling with a whitespace-only reason is 400`() =
        testDbApp(setupData = ::setup) { client, db ->
            val admin = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val tws = db.seed.tableWithSession("CIR2")
            val item = db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)

            val response =
                client.post("/api/items/cancel/${tws.tableId}") {
                    bearerAuth(admin)
                    setBody(json("""{"itemIds":[$item],"reason":"   "}"""))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        }
}
