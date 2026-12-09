package org.example.project.features.issuereport

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.example.project.features.issuereport.data.repository.IssueReportSettingsRepositoryImpl
import org.example.project.features.update.data.crypto.TokenCipher
import org.example.project.features.update.data.repository.UpdateSettingsRepositoryImpl
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The authorization surface of `/api/issue-reports`. The route registry denies by default, so a
 * 200 here also proves the rule module is registered, and the token never comes back out. On TestDb.
 */
@Tag("testdb")
@DisplayName("IssueReportRoutes")
class IssueReportRoutesTest {
    /** The settings singleton as a fresh install inserts it (`insertDefaultsIfAbsent`), then [isPublic] on it. */
    private fun TestDbScope.seedVisibility(isPublic: Boolean) {
        val settings = IssueReportSettingsRepositoryImpl(engine) { Instant.now() }
        seed.write { settings.insertDefaultsIfAbsent() }
        // No repository writes the visibility alone (`saveTarget` needs an owner the fresh row lacks).
        check(seed.rows.update("issue_report_settings", mapOf("is_public" to isPublic), mapOf("id" to 1)) == 1L)
    }

    /** Seals under a key this process does not hold, so the server reads it back as UNREADABLE. */
    private fun TestDbScope.seedSealedToken(plaintext: String): String {
        val sealed = TokenCipher(TokenCipher.generateKeyBase64()).encrypt(plaintext)
        val settings = IssueReportSettingsRepositoryImpl(engine) { Instant.now() }
        seed.write {
            settings.insertDefaultsIfAbsent()
            settings.storeToken(ciphertext = sealed.ciphertextBase64, nonce = sealed.nonceBase64)
        }
        return sealed.ciphertextBase64
    }

    /** Seals an UPDATE token under a key this process does not hold, so it reads back as UNREADABLE. */
    private fun TestDbScope.seedUnreadableUpdateToken(plaintext: String): String {
        val sealed = TokenCipher(TokenCipher.generateKeyBase64()).encrypt(plaintext)
        val settings = UpdateSettingsRepositoryImpl(engine) { Instant.now() }
        seed.write {
            settings.insertDefaultsIfAbsent()
            settings.storeToken(ciphertext = sealed.ciphertextBase64, nonce = sealed.nonceBase64)
        }
        return sealed.ciphertextBase64
    }

    private fun json(text: String) = TextContent(text, ContentType.Application.Json)

    private fun report(includeLogs: Boolean = false) =
        json("""{"title":"Printer jams","description":"It jammed twice today.","source":"ADMIN","includeLogs":$includeLogs}""")

    private fun settingsBody(apiBaseUrl: String) = json("""{"owner":"DDZzzzz12","repo":"POS-KMP","apiBaseUrl":"$apiBaseUrl","isPublic":false}""")

    @Test
    @DisplayName("manager POST /preview reaches the service (200)")
    fun `a manager may preview a report`() =
        testDbApp(setupData = { it.seed.manager() }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response =
                client.post("/api/issue-reports/preview") {
                    bearerAuth(token)
                    setBody(report())
                }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")
            assertTrue(response.bodyAsText().contains("Printer jams"))
            val obj = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val previewId = obj["previewId"]?.toString()?.trim('"')
            assertTrue(previewId != null && previewId.length == 32, "expected a previewId: ${response.bodyAsText()}")
        }

    @Test
    @DisplayName("POST with includeLogs but no previewId is 400 even for a private repository")
    fun `logs are never sent without a preview`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            db.seedVisibility(isPublic = false)
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.post("/api/issue-reports") {
                    bearerAuth(token)
                    setBody(report(includeLogs = true))
                }
            assertEquals(HttpStatusCode.BadRequest, response.status, "body: ${response.bodyAsText()}")
            assertTrue(response.bodyAsText().contains("preview"), response.bodyAsText())
        }

    @Test
    @DisplayName("POST with a previewId this caller never received is 409")
    fun `an unknown preview is refused`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.post("/api/issue-reports") {
                    bearerAuth(token)
                    setBody(
                        json(
                            """{"title":"Printer jams","description":"It jammed.","source":"ADMIN",""" +
                                """"previewId":"0123456789abcdef0123456789abcdef"}""",
                        ),
                    )
                }
            assertEquals(HttpStatusCode.Conflict, response.status, "body: ${response.bodyAsText()}")
            assertTrue(response.bodyAsText().contains("preview again"), response.bodyAsText())
        }

    @Test
    @DisplayName("manager POST with no token configured is 409")
    fun `filing without a token is a conflict`() =
        testDbApp(setupData = { it.seed.manager() }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response =
                client.post("/api/issue-reports") {
                    bearerAuth(token)
                    setBody(report())
                }
            assertEquals(HttpStatusCode.Conflict, response.status, "body: ${response.bodyAsText()}")
        }

    @Test
    @DisplayName("manager GET/PUT settings and PUT/DELETE token are 403")
    fun `a manager cannot configure reporting`() =
        testDbApp(setupData = { it.seed.manager() }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val read = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, read.status, "body: ${read.bodyAsText()}")
            val save =
                client.put("/api/issue-reports/settings") {
                    bearerAuth(token)
                    setBody(settingsBody("https://api.github.com"))
                }
            assertEquals(HttpStatusCode.Forbidden, save.status, "body: ${save.bodyAsText()}")
            val set =
                client.put("/api/issue-reports/token") {
                    bearerAuth(token)
                    setBody(json("""{"token":"not-a-real-token"}"""))
                }
            assertEquals(HttpStatusCode.Forbidden, set.status, "body: ${set.bodyAsText()}")
            val clear = client.delete("/api/issue-reports/token") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, clear.status, "body: ${clear.bodyAsText()}")
        }

    @Test
    @DisplayName("admin GET /settings shows NONE and carries no token key")
    fun `the settings read of a fresh install has no token`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")
            val obj = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("NONE", obj["tokenState"]?.toString()?.trim('"'))
            assertEquals("NONE", obj["updateTokenState"]?.toString()?.trim('"'))
            assertEquals("false", obj["useUpdateToken"]?.toString())
            val allowed = setOf("tokenState", "tokenPreview", "tokenSetAt", "useUpdateToken", "updateTokenState")
            val tokenKeys = obj.keys.filter { it.contains("token", ignoreCase = true) }.toSet()
            assertEquals(allowed, tokenKeys.intersect(allowed))
            assertEquals(emptySet(), tokenKeys - allowed, "unexpected token key in $obj")
        }

    @Test
    @DisplayName("GET /settings shows the update token's state and nothing of it")
    fun `the settings read shows the update token state only`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val ciphertext = db.seedUnreadableUpdateToken("github_pat_11UPDATE_supersecretupdate")
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")
            val body = response.bodyAsText()
            val obj = Json.parseToJsonElement(body).jsonObject
            assertEquals("UNREADABLE", obj["updateTokenState"]?.toString()?.trim('"'))
            assertEquals("NONE", obj["tokenState"]?.toString()?.trim('"'))
            assertFalse(body.contains("supersecretupdate"), "update token leaked: $body")
            assertFalse(body.contains(ciphertext), "update ciphertext leaked: $body")
        }

    @Test
    @DisplayName("PUT /settings choosing the update token for another host is 400")
    fun `the update token is never retargeted to a foreign host`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val evil =
                client.put("/api/issue-reports/settings") {
                    bearerAuth(token)
                    setBody(
                        json(
                            """{"owner":"DDZzzzz12","repo":"POS-KMP","apiBaseUrl":"https://github.evil.example/api/v3",""" +
                                """"isPublic":false,"useUpdateToken":true}""",
                        ),
                    )
                }
            assertEquals(HttpStatusCode.BadRequest, evil.status, "body: ${evil.bodyAsText()}")
            assertTrue(evil.bodyAsText().contains("update source"), evil.bodyAsText())
            // A stable code, so the client can localize the refusal instead of showing this English detail.
            assertTrue(evil.bodyAsText().contains("ISSUE_REPORT_UPDATE_TOKEN_HOST_MISMATCH"), evil.bodyAsText())

            val after = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            val obj = Json.parseToJsonElement(after.bodyAsText()).jsonObject
            assertEquals("false", obj["useUpdateToken"]?.toString())
            assertEquals("https://api.github.com", obj["apiBaseUrl"]?.toString()?.trim('"'))
        }

    @Test
    @DisplayName("an unreadable sealed token leaks neither plaintext nor ciphertext")
    fun `the settings read never returns the stored token`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val ciphertext = db.seedSealedToken("github_pat_11ABCDEFG_supersecretvalue")
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/issue-reports/settings") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")
            val body = response.bodyAsText()
            assertFalse(body.contains("github_pat_11ABCDEFG_supersecretvalue"), "plaintext leaked: $body")
            assertFalse(body.contains("supersecret"), "part of the plaintext leaked: $body")
            assertFalse(body.contains(ciphertext), "ciphertext leaked: $body")
            assertTrue(body.contains("UNREADABLE"), "expected the undecryptable state: $body")
        }

    @Test
    @DisplayName("PUT /settings with an http base url is 400")
    fun `a plaintext base url is refused`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.put("/api/issue-reports/settings") {
                    bearerAuth(token)
                    setBody(settingsBody("http://evil.example"))
                }
            assertEquals(HttpStatusCode.BadRequest, response.status, "body: ${response.bodyAsText()}")
        }

    @Test
    @DisplayName("PUT /settings with a raw IP base url is 400")
    fun `a raw ip base url is refused`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.put("/api/issue-reports/settings") {
                    bearerAuth(token)
                    setBody(settingsBody("https://192.168.1.10"))
                }
            assertEquals(HttpStatusCode.BadRequest, response.status, "body: ${response.bodyAsText()}")
        }

    @Test
    @DisplayName("POST with includeLogs against a public repository is 400")
    fun `logs are refused for a public repository`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            db.seedVisibility(isPublic = true)
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.post("/api/issue-reports") {
                    bearerAuth(token)
                    setBody(report(includeLogs = true))
                }
            assertEquals(HttpStatusCode.BadRequest, response.status, "body: ${response.bodyAsText()}")
        }

    @Test
    @DisplayName("unauthenticated POST is 401")
    fun `an unauthenticated report is refused`() =
        testDbApp { client, _ ->
            val response = client.post("/api/issue-reports") { setBody(report()) }
            assertEquals(HttpStatusCode.Unauthorized, response.status, "body: ${response.bodyAsText()}")
        }
}
