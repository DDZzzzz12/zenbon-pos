package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of `POST /api/v1/client-errors`: the log-only report a client posts for an error it showed. The
 * credential is a paired device token or a JWT that carries a device id; nothing is persisted.
 */
@Tag("testdb")
class ClientErrorRoutesTest {
    private fun report(
        app: String = "ADMIN",
        kind: String = "FROM_SERVER",
        id: String = "err-0001",
    ) = """{"clientErrorId":"$id","occurredAt":"2026-11-27T10:00:00Z","app":"$app","kind":"$kind",""" +
        """"title":"Fehler","message":"Der Server antwortete nicht","code":"INTERNAL_ERROR","httpStatus":500,"traceId":"abc"}"""

    private suspend fun HttpClient.send(
        bearer: String?,
        body: String,
    ): HttpResponse =
        post("/api/v1/client-errors") {
            bearer?.let { bearerAuth(it) }
            setBody(TextContent(body, ContentType.Application.Json))
        }

    @Test
    fun `a bearer token that carries a device id may report an error and gets the id echoed with logged true`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = "client-error-device")

            val res = client.send(token, report())

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = Json.parseToJsonElement(res.bodyAsText()).jsonObject
            assertEquals("err-0001", body.getValue("clientErrorId").jsonPrimitive.content)
            assertTrue(body.getValue("logged").jsonPrimitive.boolean)
        }

    @Test
    fun `an anonymous caller and a bogus device token are 401`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.send(null, report()).status)
            val bogus =
                client.post("/api/v1/client-errors") {
                    header("X-Device-Token", "not-a-paired-device")
                    setBody(TextContent(report(), ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.Unauthorized, bogus.status)
        }

    @Test
    fun `a malformed or oversized report is 400 and is not logged`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = "client-error-device")

            assertEquals(HttpStatusCode.BadRequest, client.send(token, report(app = "SPREADSHEET")).status)
            assertEquals(HttpStatusCode.BadRequest, client.send(token, report(kind = "WHATEVER")).status)
            assertEquals(HttpStatusCode.BadRequest, client.send(token, report(id = "x".repeat(65))).status)
            val tooLong = report().replace("Fehler", "x".repeat(2001))
            assertEquals(HttpStatusCode.BadRequest, client.send(token, tooLong).status)
        }
}
