package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of `/api/card-terminals` and `/api/card-settlements`: registration and its validation, read, update,
 * soft delete, the connection calls against a terminal that is not there, and the capability split.
 *
 * No test talks to a real ZVT terminal: "connect" goes to a local port nobody listens on, which fails at once.
 */
@Tag("testdb")
class CardTerminalRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    private fun terminalJson(
        shopId: Long,
        name: String = "Kasse 1 Terminal",
        host: String = "127.0.0.1",
        port: Int = 20007,
        password: String = "000000",
    ) = """{"name":"$name","host":"$host","port":$port,"password":"$password","shopInfoId":$shopId}"""

    private suspend fun HttpClient.json(
        put: Boolean,
        path: String,
        token: String,
        body: String,
    ): HttpResponse {
        val content = TextContent(body, ContentType.Application.Json)
        return if (put) {
            put(path) {
                bearerAuth(token)
                setBody(content)
            }
        } else {
            post(path) {
                bearerAuth(token)
                setBody(content)
            }
        }
    }

    private suspend fun HttpClient.register(
        token: String,
        body: String,
    ): Long {
        val res = json(false, "/api/card-terminals", token, body)
        assertEquals(HttpStatusCode.Created, res.status, res.bodyAsText())
        return obj(res.bodyAsText()).getValue("id").jsonPrimitive.long
    }

    @Test
    fun `register returns 201 without the password, and list and get return the terminal`() {
        var shopId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val created = client.json(false, "/api/card-terminals", token, terminalJson(shopId, password = "424242"))
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            assertFalse(created.bodyAsText().contains("424242"), "the terminal password must never leave the server")
            val body = obj(created.bodyAsText())
            assertEquals("Kasse 1 Terminal", body.getValue("name").jsonPrimitive.content)
            assertEquals(20007, body.getValue("port").jsonPrimitive.int)
            assertTrue(body.getValue("isActive").jsonPrimitive.boolean)
            assertFalse(body.getValue("isConnected").jsonPrimitive.boolean)
            val id = body.getValue("id").jsonPrimitive.long

            val list = client.get("/api/card-terminals") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, list.status)
            assertEquals(
                listOf(id),
                Json.parseToJsonElement(list.bodyAsText()).jsonArray.map {
                    it.jsonObject
                        .getValue("id")
                        .jsonPrimitive.long
                },
            )
            assertFalse(list.bodyAsText().contains("424242"))

            val one = client.get("/api/card-terminals/$id") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, one.status)
            assertEquals(id, obj(one.bodyAsText()).getValue("id").jsonPrimitive.long)

            val available = client.get("/api/card-terminals/available") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, available.status)
            assertEquals(0, Json.parseToJsonElement(available.bodyAsText()).jsonArray.size, "a terminal that never connected is not available")
        }
    }

    @Test
    fun `register refuses an unknown shop, invalid fields and a malformed body`() {
        var shopId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.NotFound, client.json(false, "/api/card-terminals", token, terminalJson(999999)).status)
            val invalid =
                listOf(
                    terminalJson(shopId, name = " "),
                    terminalJson(shopId, host = ""),
                    terminalJson(shopId, port = 0),
                    terminalJson(shopId, port = 65536),
                    terminalJson(shopId, password = ""),
                    "{\"name\":\"x\"}",
                )
            for (body in invalid) {
                val res = client.json(false, "/api/card-terminals", token, body)
                assertEquals(HttpStatusCode.BadRequest, res.status, "$body -> ${res.bodyAsText()}")
            }
            val list = client.get("/api/card-terminals") { bearerAuth(token) }
            assertEquals(0, Json.parseToJsonElement(list.bodyAsText()).jsonArray.size, "nothing refused was stored")
        }
    }

    @Test
    fun `update changes the named fields and validates them, delete deactivates`() {
        var shopId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.register(token, terminalJson(shopId))

            val renamed = client.json(true, "/api/card-terminals/$id", token, """{"name":"Theke","port":20008}""")
            assertEquals(HttpStatusCode.OK, renamed.status, renamed.bodyAsText())
            val body = obj(renamed.bodyAsText())
            assertEquals("Theke", body.getValue("name").jsonPrimitive.content)
            assertEquals(20008, body.getValue("port").jsonPrimitive.int)
            assertEquals("127.0.0.1", body.getValue("host").jsonPrimitive.content)

            for (bad in listOf("""{"name":""}""", """{"host":" "}""", """{"port":70000}""", """{"password":""}""", "[]")) {
                val res = client.json(true, "/api/card-terminals/$id", token, bad)
                assertEquals(HttpStatusCode.BadRequest, res.status, "$bad -> ${res.bodyAsText()}")
            }
            assertEquals("Theke", obj(client.get("/api/card-terminals/$id") { bearerAuth(token) }.bodyAsText()).getValue("name").jsonPrimitive.content)
            assertEquals(HttpStatusCode.NotFound, client.json(true, "/api/card-terminals/999999", token, """{"name":"X"}""").status)

            val deleted = client.delete("/api/card-terminals/$id") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NoContent, deleted.status)
            val after = obj(client.get("/api/card-terminals/$id") { bearerAuth(token) }.bodyAsText())
            assertFalse(after.getValue("isActive").jsonPrimitive.boolean, "delete keeps the row and deactivates it")
            assertEquals(HttpStatusCode.NotFound, client.delete("/api/card-terminals/999999") { bearerAuth(token) }.status)
        }
    }

    @Test
    fun `connect to a terminal that does not answer is 503 and leaves it disconnected`() {
        var shopId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.register(token, terminalJson(shopId, port = closedPort()))

            val connect = client.post("/api/card-terminals/$id/connect") { bearerAuth(token) }
            assertEquals(HttpStatusCode.ServiceUnavailable, connect.status, connect.bodyAsText())
            assertFalse(obj(client.get("/api/card-terminals/$id") { bearerAuth(token) }.bodyAsText()).getValue("isConnected").jsonPrimitive.boolean)

            for (action in listOf("status", "diagnosis")) {
                val res = client.post("/api/card-terminals/$id/$action") { bearerAuth(token) }
                assertEquals(HttpStatusCode.ServiceUnavailable, res.status, "$action -> ${res.bodyAsText()}")
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/card-terminals/$id/totals-preview") { bearerAuth(token) }.status)

            val disconnect = client.post("/api/card-terminals/$id/disconnect") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, disconnect.status, disconnect.bodyAsText())
            assertFalse(obj(disconnect.bodyAsText()).getValue("isConnected").jsonPrimitive.boolean)
        }
    }

    @Test
    fun `unknown and malformed terminal ids are 404 and 400 on every id route`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/card-terminals/999999") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("/api/card-terminals/999999/connect") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("/api/card-terminals/999999/disconnect") { bearerAuth(token) }.status)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/card-terminals/abc") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.json(true, "/api/card-terminals/abc", token, """{"name":"X"}""").status)
            assertEquals(HttpStatusCode.BadRequest, client.delete("/api/card-terminals/abc") { bearerAuth(token) }.status)
            for (action in listOf("connect", "disconnect", "status", "diagnosis")) {
                assertEquals(HttpStatusCode.BadRequest, client.post("/api/card-terminals/abc/$action") { bearerAuth(token) }.status, action)
            }
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/card-terminals/abc/totals-preview") { bearerAuth(token) }.status)
        }

    @Test
    fun `settlement reads need a numeric Z-Bon id and return an empty report for a Z-Bon without settlements`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val list = client.get("/api/card-settlements?zbonId=1") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, list.status, list.bodyAsText())
            assertEquals(0, Json.parseToJsonElement(list.bodyAsText()).jsonArray.size)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/card-settlements") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/card-settlements?zbonId=x") { bearerAuth(token) }.status)

            val report = client.get("/api/card-settlements/1/reconciliation") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, report.status, report.bodyAsText())
            val body = obj(report.bodyAsText())
            assertEquals(1L, body.getValue("zbonId").jsonPrimitive.long)
            assertEquals(0L, body.getValue("totalAmountCents").jsonPrimitive.long)
            assertEquals(0, body.getValue("settlements").jsonArray.size)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/card-settlements/x/reconciliation") { bearerAuth(token) }.status)
        }

    @Test
    fun `a cashier may list terminals but not register, change or operate them`() {
        var shopId = 0L
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.cashier()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val id = client.register(TestAuthHelper.loginAsAdmin(client), terminalJson(shopId))
            val cashier = TestAuthHelper.loginAsCashier(client)

            assertEquals(HttpStatusCode.OK, client.get("/api/card-terminals") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/card-terminals/$id") { bearerAuth(cashier) }.status)

            assertEquals(HttpStatusCode.Forbidden, client.json(false, "/api/card-terminals", cashier, terminalJson(shopId)).status)
            assertEquals(HttpStatusCode.Forbidden, client.json(true, "/api/card-terminals/$id", cashier, """{"name":"X"}""").status)
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/card-terminals/$id") { bearerAuth(cashier) }.status)
            for (action in listOf("connect", "disconnect", "diagnosis")) {
                assertEquals(HttpStatusCode.Forbidden, client.post("/api/card-terminals/$id/$action") { bearerAuth(cashier) }.status, action)
            }
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/card-settlements?zbonId=1") { bearerAuth(cashier) }.status)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/card-terminals").status)
        }
    }
}
