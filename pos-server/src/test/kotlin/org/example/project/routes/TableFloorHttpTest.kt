package org.example.project.routes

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
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.websocket.PendingBillingRequestStore
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.loginAsAuditor
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of the floor routes `POST /api/tables/batch-update-positions`, `GET /api/tables/sessions`,
 * `GET /api/tables/sync/{lastSyncTime}`, `POST /api/tables/sessions/{sessionId}/assign-customer`,
 * `DELETE /api/tables/sessions/{sessionId}/remove-customer` and `GET /api/tables/billing-requests/pending`.
 */
@Tag("testdb")
class TableFloorHttpTest {
    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        json: String,
    ): HttpResponse =
        post(path) {
            bearerAuth(token)
            setBody(TextContent(json, ContentType.Application.Json))
        }

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun update(
        id: Long,
        width: String = "80",
        rotation: String = "90",
    ) = """{"tableId":$id,"positionX":10.5,"positionY":20.0,"rotation":$rotation,"width":$width,"height":60}"""

    @Test
    fun `batch-update-positions moves tables and reports the counts`() {
        var first = 0L
        var second = 0L
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                first = db.seed.table("F1").id
                second = db.seed.table("F2").id
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.postJson("/api/tables/batch-update-positions", token, """{"updates":[${update(first)},${update(second)}]}""")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = obj(response.bodyAsText())
            assertTrue(body.getValue("success").jsonPrimitive.boolean)
            assertEquals(2, body.getValue("updatedCount").jsonPrimitive.int)
            assertEquals(2, body.getValue("requestedCount").jsonPrimitive.int)

            val moved = obj(client.get("/api/tables/$first") { bearerAuth(token) }.bodyAsText())
            assertEquals(10.5f, moved.getValue("positionX").jsonPrimitive.float)
            assertEquals(20.0f, moved.getValue("positionY").jsonPrimitive.float)
            assertEquals(90f, moved.getValue("rotation").jsonPrimitive.float)
            assertEquals(80f, moved.getValue("width").jsonPrimitive.float)
            assertEquals(60f, moved.getValue("height").jsonPrimitive.float)
        }
    }

    @Test
    fun `batch-update-positions refuses an empty batch, a zero width and an out-of-range rotation`() {
        var table = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            table = db.seed.table("F1").id
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/tables/batch-update-positions", token, """{"updates":[]}""").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.postJson("/api/tables/batch-update-positions", token, """{"updates":[${update(table, width = "0")}]}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.postJson("/api/tables/batch-update-positions", token, """{"updates":[${update(table, rotation = "400")}]}""").status,
            )
            assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/tables/batch-update-positions", token, "{not json").status)
            val untouched = obj(client.get("/api/tables/$table") { bearerAuth(token) }.bodyAsText())
            assertTrue(untouched.getValue("positionX") == JsonNull || untouched.getValue("positionX").jsonPrimitive.float != 10.5f)
        }
    }

    @Test
    fun `sessions lists and filters, and sync returns only tables changed after the timestamp`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.tableWithSession("S1")
            val done = db.seed.tableWithSession("S2")
            db.seed.completeAndFree(done)
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            suspend fun sessions(query: String) =
                Json
                    .parseToJsonElement(
                        client
                            .get("/api/tables/sessions$query") { bearerAuth(token) }
                            .also {
                                assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
                            }.bodyAsText(),
                    ).jsonArray

            assertEquals(
                setOf("S1", "S2"),
                sessions("")
                    .map {
                        it.jsonObject
                            .getValue("tableNumber")
                            .jsonPrimitive.content
                    }.toSet(),
            )
            assertEquals(
                listOf("S1"),
                sessions("?completed=false").map {
                    it.jsonObject
                        .getValue("tableNumber")
                        .jsonPrimitive.content
                },
            )
            assertEquals(
                listOf("S2"),
                sessions("?completed=true").map {
                    it.jsonObject
                        .getValue("tableNumber")
                        .jsonPrimitive.content
                },
            )
            assertEquals(1, sessions("?limit=1").size)
            // Unparseable filters are ignored, as the route documents.
            assertEquals(2, sessions("?employeeId=nope&startDate=nope").size)

            val all = Json.parseToJsonElement(client.get("/api/tables/sync/2000-01-01T00:00:00") { bearerAuth(token) }.bodyAsText()).jsonArray
            assertEquals(
                setOf("S1", "S2"),
                all
                    .map {
                        it.jsonObject
                            .getValue("tableNumber")
                            .jsonPrimitive.content
                    }.toSet(),
            )
            val none = client.get("/api/tables/sync/2100-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, none.status)
            assertEquals(0, Json.parseToJsonElement(none.bodyAsText()).jsonArray.size)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/tables/sync/yesterday") { bearerAuth(token) }.status)
        }

    private suspend fun HttpClient.newCustomer(token: String): String {
        val response =
            postJson(
                "/api/customers",
                token,
                """{"customerNumber":"C-1","firstName":"Erika","lastName":"Muster"}""",
            )
        assertTrue(response.status.value in 200..201, response.bodyAsText())
        return obj(response.bodyAsText()).getValue("id").jsonPrimitive.content
    }

    @Test
    fun `assign-customer and remove-customer link and unlink the session's customer`() {
        var sessionId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            sessionId = db.seed.tableWithSession("A1").sessionId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val customer = client.newCustomer(token)

            val assigned =
                client.postJson(
                    "/api/tables/sessions/$sessionId/assign-customer",
                    token,
                    """{"customerId":"$customer","deliveryAddressId":null,"isDelivery":false}""",
                )
            assertEquals(HttpStatusCode.OK, assigned.status, assigned.bodyAsText())
            val linked = obj(assigned.bodyAsText())
            assertEquals(
                sessionId,
                linked
                    .getValue("id")
                    .jsonPrimitive.content
                    .toLong(),
            )
            assertEquals(
                customer,
                linked
                    .getValue("customer")
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.content,
            )
            assertEquals(false, linked.getValue("isDelivery").jsonPrimitive.boolean)

            val removed = client.delete("/api/tables/sessions/$sessionId/remove-customer") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, removed.status, removed.bodyAsText())
            assertEquals(JsonNull, obj(removed.bodyAsText()).getValue("customer"))
        }
    }

    @Test
    fun `assign-customer with an unknown customer is 404`() {
        var open = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            open = db.seed.tableWithSession("A1").sessionId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.postJson(
                    "/api/tables/sessions/$open/assign-customer",
                    token,
                    """{"customerId":"${UUID.randomUUID()}","deliveryAddressId":null,"isDelivery":false}""",
                )
            assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
        }
    }

    @Test
    fun `assign-customer and remove-customer refuse bad ids, unknown sessions, a missing address and a completed session`() {
        var open = 0L
        var done = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            open = db.seed.tableWithSession("A1").sessionId
            val finished = db.seed.tableWithSession("A2")
            db.seed.completeAndFree(finished)
            done = finished.sessionId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val customer = client.newCustomer(token)
            val body = """{"customerId":"$customer","deliveryAddressId":null,"isDelivery":false}"""

            assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/tables/sessions/abc/assign-customer", token, body).status)
            assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/tables/sessions/0/assign-customer", token, body).status)
            assertEquals(HttpStatusCode.BadRequest, client.delete("/api/tables/sessions/abc/remove-customer") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.postJson("/api/tables/sessions/999999/assign-customer", token, body).status)
            assertEquals(HttpStatusCode.NotFound, client.delete("/api/tables/sessions/999999/remove-customer") { bearerAuth(token) }.status)
            val noAddress =
                client.postJson(
                    "/api/tables/sessions/$open/assign-customer",
                    token,
                    """{"customerId":"$customer","deliveryAddressId":null,"isDelivery":true}""",
                )
            assertEquals(HttpStatusCode.BadRequest, noAddress.status, noAddress.bodyAsText())
            assertEquals(HttpStatusCode.Conflict, client.postJson("/api/tables/sessions/$done/assign-customer", token, body).status)
            assertEquals(HttpStatusCode.Conflict, client.delete("/api/tables/sessions/$done/remove-customer") { bearerAuth(token) }.status)
        }
    }

    @Test
    fun `billing-requests pending returns only the caller's own parked requests`() =
        testDbApp(setupData = { db ->
            PendingBillingRequestStore.reset()
            db.seed.admin()
            db.seed.tableWithSession("B1")
        }) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val owner = TestAuthHelper.loginAs(client, "tbl_B1")

            val before = client.get("/api/tables/billing-requests/pending") { bearerAuth(owner) }
            assertEquals(HttpStatusCode.OK, before.status, before.bodyAsText())
            assertEquals(0, Json.parseToJsonElement(before.bodyAsText()).jsonArray.size)

            val tableId = db.seed.tableByNumber("B1").id
            val ask = client.post("/api/tables/$tableId/request-billing") { bearerAuth(admin) }
            assertEquals(HttpStatusCode.OK, ask.status, ask.bodyAsText())

            val pending = Json.parseToJsonElement(client.get("/api/tables/billing-requests/pending") { bearerAuth(owner) }.bodyAsText()).jsonArray
            val request = pending.single().jsonObject
            assertEquals("B1", request.getValue("tableNumber").jsonPrimitive.content)
            assertEquals("ADM001", request.getValue("requestingEmployeeNumber").jsonPrimitive.content)
            val others = Json.parseToJsonElement(client.get("/api/tables/billing-requests/pending") { bearerAuth(admin) }.bodyAsText()).jsonArray
            assertEquals(0, others.size)
            PendingBillingRequestStore.reset()
        }

    @Test
    fun `the floor routes need a token and the table capability`() {
        var session = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            session = db.seed.tableWithSession("P1").sessionId
        }) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val auditor = client.loginAsAuditor(db, admin)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tables/sessions").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tables/sync/2000-01-01T00:00:00").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tables/billing-requests/pending").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/tables/batch-update-positions").status)
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/tables/sessions/$session/remove-customer").status)

            assertEquals(HttpStatusCode.OK, client.get("/api/tables/sessions") { bearerAuth(auditor) }.status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.postJson("/api/tables/batch-update-positions", auditor, """{"updates":[${update(1)}]}""").status,
            )
            assertEquals(
                HttpStatusCode.Forbidden,
                client
                    .postJson(
                        "/api/tables/sessions/$session/assign-customer",
                        auditor,
                        """{"customerId":"${UUID.randomUUID()}","deliveryAddressId":null,"isDelivery":false}""",
                    ).status,
            )
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/tables/sessions/$session/remove-customer") { bearerAuth(auditor) }.status)
        }
    }
}
