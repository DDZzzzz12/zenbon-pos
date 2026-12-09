package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.loginAsAuditor
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** HTTP contract of `PATCH /api/room-elements/{id}/position`, `PATCH /api/room-elements/{id}/dimensions` and `GET /api/room-elements/sync/{lastSyncTime}`. */
@Tag("testdb")
class RoomElementHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private suspend fun HttpClient.send(
        patch: Boolean,
        path: String,
        token: String,
        json: String,
    ): HttpResponse {
        val body = TextContent(json, ContentType.Application.Json)
        return if (patch) {
            patch(path) {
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

    private suspend fun HttpClient.newElement(token: String): Long {
        val response =
            send(
                patch = false,
                path = "/api/room-elements",
                token = token,
                json = """{"elementType":"WALL","positionX":10.0,"positionY":20.0,"width":100.0,"height":50.0,"locationTypeId":1}""",
            )
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return obj(response.bodyAsText()).getValue("id").jsonPrimitive.long
    }

    @Test
    fun `position and dimensions each change only their own fields`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.newElement(token)

            val moved = client.send(true, "/api/room-elements/$id/position", token, """{"positionX":1.5,"positionY":2.5,"rotation":45}""")
            assertEquals(HttpStatusCode.OK, moved.status, moved.bodyAsText())
            val afterMove = obj(moved.bodyAsText())
            assertEquals(1.5f, afterMove.getValue("positionX").jsonPrimitive.float)
            assertEquals(2.5f, afterMove.getValue("positionY").jsonPrimitive.float)
            assertEquals(45f, afterMove.getValue("rotation").jsonPrimitive.float)
            assertEquals(100f, afterMove.getValue("width").jsonPrimitive.float)

            val resized = client.send(true, "/api/room-elements/$id/dimensions", token, """{"width":120.0,"height":30.0}""")
            assertEquals(HttpStatusCode.OK, resized.status, resized.bodyAsText())
            val afterResize = obj(resized.bodyAsText())
            assertEquals(120f, afterResize.getValue("width").jsonPrimitive.float)
            assertEquals(30f, afterResize.getValue("height").jsonPrimitive.float)
            assertEquals(1.5f, afterResize.getValue("positionX").jsonPrimitive.float)

            val stored = obj(client.get("/api/room-elements/$id") { bearerAuth(token) }.bodyAsText())
            assertEquals(afterResize, stored)
        }

    @Test
    fun `position and dimensions refuse bad ids, unknown elements and invalid values`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.newElement(token)
            val position = """{"positionX":1.0,"positionY":2.0}"""
            val size = """{"width":10.0,"height":10.0}"""

            assertEquals(HttpStatusCode.BadRequest, client.send(true, "/api/room-elements/abc/position", token, position).status)
            assertEquals(HttpStatusCode.BadRequest, client.send(true, "/api/room-elements/0/dimensions", token, size).status)
            assertEquals(HttpStatusCode.NotFound, client.send(true, "/api/room-elements/999999/position", token, position).status)
            assertEquals(HttpStatusCode.NotFound, client.send(true, "/api/room-elements/999999/dimensions", token, size).status)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.send(true, "/api/room-elements/$id/position", token, """{"positionX":1.0,"positionY":2.0,"rotation":999}""").status,
            )
            assertEquals(HttpStatusCode.BadRequest, client.send(true, "/api/room-elements/$id/dimensions", token, """{"width":0.0,"height":10.0}""").status)
            assertEquals(HttpStatusCode.BadRequest, client.send(true, "/api/room-elements/$id/dimensions", token, "{not json").status)

            val unchanged = obj(client.get("/api/room-elements/$id") { bearerAuth(token) }.bodyAsText())
            assertEquals(10f, unchanged.getValue("positionX").jsonPrimitive.float)
            assertEquals(100f, unchanged.getValue("width").jsonPrimitive.float)
        }

    @Test
    fun `sync returns only elements changed after the timestamp`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = client.newElement(token)

            val all = client.get("/api/room-elements/sync/2000-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, all.status, all.bodyAsText())
            assertEquals(
                listOf(id),
                Json.parseToJsonElement(all.bodyAsText()).jsonArray.map {
                    it.jsonObject
                        .getValue("id")
                        .jsonPrimitive.long
                },
            )

            val none = client.get("/api/room-elements/sync/2100-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, none.status)
            assertEquals(0, Json.parseToJsonElement(none.bodyAsText()).jsonArray.size)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/room-elements/sync/yesterday") { bearerAuth(token) }.status)
        }

    @Test
    fun `the three routes need a token, and the two writes need the config capability`() =
        testDbApp(setupData = { db ->
            db.seed.shop()
            db.seed.admin()
        }) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val id = client.newElement(admin)
            val auditor = client.loginAsAuditor(db, admin)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/room-elements/sync/2000-01-01T00:00:00").status)
            assertEquals(HttpStatusCode.Unauthorized, client.patch("/api/room-elements/$id/position").status)
            assertEquals(HttpStatusCode.Unauthorized, client.patch("/api/room-elements/$id/dimensions").status)

            assertEquals(HttpStatusCode.OK, client.get("/api/room-elements/sync/2000-01-01T00:00:00") { bearerAuth(auditor) }.status)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.send(true, "/api/room-elements/$id/position", auditor, """{"positionX":1.0,"positionY":2.0}""").status,
            )
            assertEquals(HttpStatusCode.Forbidden, client.send(true, "/api/room-elements/$id/dimensions", auditor, """{"width":10.0,"height":10.0}""").status)
        }
}
