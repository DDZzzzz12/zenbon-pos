package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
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
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.extra
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** HTTP contract of `GET /api/choice-groups`, `GET /api/choice-groups/sync/{lastSyncTime}`, `POST /api/choice-groups` and `PUT /api/choice-groups/{id}`. */
@Tag("testdb")
class ChoiceGroupHttpTest {
    private var small = 0
    private var large = 0

    private fun seed(db: TestDbScope) {
        db.seed.admin()
        db.seed.cashier()
        db.seed.shop()
        db.seed.defaultVatRates()
        small = db.seed.extra("Klein", price = "0.0000")
        large = db.seed.extra("Gross", price = "0.0000")
    }

    private suspend fun HttpClient.send(
        put: Boolean,
        path: String,
        token: String,
        json: String,
    ): HttpResponse {
        val body = TextContent(json, ContentType.Application.Json)
        return if (put) {
            put(path) {
                bearerAuth(token)
                setBody(body)
            }
        } else {
            post(path) {
                bearerAuth(token)
                setBody(body)
            }
        }
    }

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun createJson(name: String = "Größe") =
        """{"name":"$name","minSelections":1,"maxSelections":1,"options":[""" +
            """{"optionId":$small,"priceDelta":"0.0000","sortPosition":0,"isDefault":true},""" +
            """{"optionId":$large,"priceDelta":"1.5000","sortPosition":1}]}"""

    private fun names(text: String) =
        Json.parseToJsonElement(text).jsonObject.getValue("items").jsonArray.map {
            it.jsonObject
                .getValue("name")
                .jsonPrimitive.content
        }

    @Test
    fun `create stores the group with its exact option deltas, and the list and sync return it`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val created = client.send(false, "/api/choice-groups", token, createJson())
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val group = obj(created.bodyAsText())
            assertEquals("Größe", group.getValue("name").jsonPrimitive.content)
            val options = group.getValue("options").jsonArray.map { it.jsonObject }
            assertEquals(listOf(small, large), options.map { it.getValue("optionId").jsonPrimitive.int })
            assertEquals(listOf("0.0000", "1.5000"), options.map { it.getValue("priceDelta").jsonPrimitive.content })

            val list = client.get("/api/choice-groups") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, list.status, list.bodyAsText())
            assertEquals(listOf("Größe"), names(list.bodyAsText()))

            assertEquals(listOf("Größe"), names(client.get("/api/choice-groups/sync/2000-01-01T00:00:00") { bearerAuth(token) }.bodyAsText()))
            assertEquals(emptyList(), names(client.get("/api/choice-groups/sync/2100-01-01T00:00:00") { bearerAuth(token) }.bodyAsText()))
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/choice-groups/sync/yesterday") { bearerAuth(token) }.status)
        }

    @Test
    fun `update rewrites name and options, and a deactivated group leaves the default list`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = obj(client.send(false, "/api/choice-groups", token, createJson()).bodyAsText()).getValue("id").jsonPrimitive.int

            val renamed =
                client.send(
                    true,
                    "/api/choice-groups/$id",
                    token,
                    """{"name":"Portion","minSelections":0,"maxSelections":2,"isActive":true,"options":[{"optionId":$large,"priceDelta":"2.2500"}]}""",
                )
            assertEquals(HttpStatusCode.OK, renamed.status, renamed.bodyAsText())
            val body = obj(renamed.bodyAsText())
            assertEquals("Portion", body.getValue("name").jsonPrimitive.content)
            assertEquals(2, body.getValue("maxSelections").jsonPrimitive.int)
            val option =
                body
                    .getValue("options")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(large, option.getValue("optionId").jsonPrimitive.int)
            assertEquals("2.2500", option.getValue("priceDelta").jsonPrimitive.content)

            val off = client.send(true, "/api/choice-groups/$id", token, """{"name":"Portion","minSelections":0,"maxSelections":2,"isActive":false}""")
            assertEquals(HttpStatusCode.OK, off.status, off.bodyAsText())
            assertEquals(emptyList(), names(client.get("/api/choice-groups") { bearerAuth(token) }.bodyAsText()))
            assertEquals(listOf("Portion"), names(client.get("/api/choice-groups?includeInactive=true") { bearerAuth(token) }.bodyAsText()))
        }

    @Test
    fun `create and update refuse invalid bodies, a malformed id and an unknown group`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = obj(client.send(false, "/api/choice-groups", token, createJson()).bodyAsText()).getValue("id").jsonPrimitive.int
            val valid = """{"name":"X","minSelections":0,"maxSelections":1,"isActive":true}"""

            assertEquals(HttpStatusCode.BadRequest, client.send(false, "/api/choice-groups", token, """{"name":" "}""").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.send(false, "/api/choice-groups", token, """{"name":"X","minSelections":3,"maxSelections":1}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.send(false, "/api/choice-groups", token, """{"name":"X","options":[{"optionId":$small,"priceDelta":"abc"}]}""").status,
            )
            assertEquals(HttpStatusCode.BadRequest, client.send(false, "/api/choice-groups", token, "{not json").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.send(true, "/api/choice-groups/$id", token, """{"name":"","minSelections":0,"maxSelections":1,"isActive":true}""").status,
            )
            assertEquals(HttpStatusCode.BadRequest, client.send(true, "/api/choice-groups/abc", token, valid).status)
            assertEquals(HttpStatusCode.NotFound, client.send(true, "/api/choice-groups/999999", token, valid).status)

            assertEquals(listOf("Größe"), names(client.get("/api/choice-groups") { bearerAuth(token) }.bodyAsText()))
        }

    @Test
    fun `reads need a token, writes need the catalog-manage capability`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            val id = obj(client.send(false, "/api/choice-groups", admin, createJson()).bodyAsText()).getValue("id").jsonPrimitive.int

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/choice-groups").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/choice-groups/sync/2000-01-01T00:00:00").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/choice-groups") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/choice-groups/sync/2000-01-01T00:00:00") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.send(false, "/api/choice-groups", cashier, createJson("Y")).status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.send(true, "/api/choice-groups/$id", cashier, """{"name":"Y","minSelections":0,"maxSelections":1,"isActive":true}""").status,
            )
            assertEquals(listOf("Größe"), names(client.get("/api/choice-groups") { bearerAuth(admin) }.bodyAsText()))
        }
}
