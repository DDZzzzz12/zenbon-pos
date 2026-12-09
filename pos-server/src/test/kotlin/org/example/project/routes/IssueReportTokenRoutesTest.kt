package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.features.update.data.crypto.TokenCipher
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of `PUT` and `DELETE /api/issue-reports/token`. Nothing here reaches GitHub: storing a token only
 * seals it into the settings row. A key is provisioned through a Koin override of [TokenCipher]; without one the
 * production binding reads `UPDATE_TOKEN_KEY`, which is unset under test.
 */
@Tag("testdb")
class IssueReportTokenRoutesTest {
    private val withKey = listOf(module { single { TokenCipher(TokenCipher.generateKeyBase64()) } })
    private val secret = "github_pat_11ABCDEFG_supersecret1234"

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private suspend fun HttpClient.putToken(
        token: String,
        value: String,
    ): HttpResponse =
        put("/api/issue-reports/token") {
            bearerAuth(token)
            setBody(TextContent("""{"token":"$value"}""", ContentType.Application.Json))
        }

    @Test
    fun `an administrator stores the token, only its state and last four characters come back, and DELETE removes it`() =
        testDbApp(setupData = { it.seed.admin() }, overrides = withKey) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val stored = client.putToken(token, secret)

            assertEquals(HttpStatusCode.OK, stored.status, stored.bodyAsText())
            val body = obj(stored.bodyAsText())
            assertEquals("SET", body.getValue("tokenState").jsonPrimitive.content)
            assertTrue(
                body
                    .getValue("tokenPreview")
                    .jsonPrimitive.content
                    .endsWith("1234"),
            )
            assertFalse(stored.bodyAsText().contains("supersecret"), "the token must never be echoed: ${stored.bodyAsText()}")
            val reread = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            assertEquals("SET", obj(reread.bodyAsText()).getValue("tokenState").jsonPrimitive.content)
            assertFalse(reread.bodyAsText().contains("supersecret"))

            val cleared = client.delete("/api/issue-reports/token") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            assertEquals("NONE", obj(cleared.bodyAsText()).getValue("tokenState").jsonPrimitive.content)

            val again = client.delete("/api/issue-reports/token") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, again.status, "DELETE is idempotent")
            assertEquals("NONE", obj(again.bodyAsText()).getValue("tokenState").jsonPrimitive.content)
        }

    @Test
    fun `a blank token is 400`() =
        testDbApp(setupData = { it.seed.admin() }, overrides = withKey) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.BadRequest, client.putToken(token, "   ").status)
        }

    @Test
    fun `without a provisioned key the token is refused with 409 and nothing is stored`() =
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.putToken(token, secret)

            assertEquals(HttpStatusCode.Conflict, res.status, res.bodyAsText())
            assertTrue(res.bodyAsText().contains("UPDATE_TOKEN_KEY"), res.bodyAsText())
            val settings = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            assertEquals("NONE", obj(settings.bodyAsText()).getValue("tokenState").jsonPrimitive.content)
        }

    @Test
    fun `both token endpoints need ISSUE_REPORT_MANAGE`() =
        testDbApp(setupData = { it.seed.manager() }, overrides = withKey) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/issue-reports/token").status)
            val manager = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.Forbidden, client.putToken(manager, secret).status)
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/issue-reports/token") { bearerAuth(manager) }.status)
        }
}
