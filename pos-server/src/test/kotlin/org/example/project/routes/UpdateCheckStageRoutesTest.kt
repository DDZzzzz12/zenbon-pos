package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.features.update.data.crypto.TokenCipher
import org.example.project.features.update.data.remote.GithubReleaseClient
import org.example.project.features.update.data.service.ClientArtifactStore
import org.example.project.features.update.data.service.UpdateStager
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of the update token, check and stage endpoints. GitHub is never reached: the release client runs on
 * a Ktor `MockEngine`, the staging and client-artifact folders are temp directories, and the token cipher gets a
 * generated key. Every request the fake saw is recorded, so "no real host" is asserted, not assumed.
 */
@Tag("testdb")
class UpdateCheckStageRoutesTest {
    private val artifact = "the server archive".toByteArray()
    private val staging: File = Files.createTempDirectory("update-staging").toFile()
    private val clients: File = Files.createTempDirectory("update-clients").toFile()
    private val requests = mutableListOf<String>()

    @AfterEach
    fun cleanUp() {
        staging.deleteRecursively()
        clients.deleteRecursively()
    }

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun sha256Hex(bytes: ByteArray) =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun release(tag: String) =
        """{"tag_name":"$tag","name":"Zenbon POS $tag","body":"notes","prerelease":false,"draft":false,
            "assets":[{"id":42,"name":"zenbon-pos-server-$tag.zip","size":1024},{"id":43,"name":"SHA256SUMS","size":64}]}"""

    /** The fake GitHub: [tag] as the latest release, or [status] for every request when it is not OK. */
    private fun fakeUpdateSource(
        tag: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): List<Module> {
        val http =
            HttpClient(
                MockEngine { request ->
                    requests += request.url.toString()
                    val path = request.url.encodedPath
                    when {
                        status != HttpStatusCode.OK -> respond("nope", status)
                        path.endsWith("/releases/latest") ->
                            respond(release(tag), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        path.endsWith("/assets/43") -> respond("${sha256Hex(artifact)}  zenbon-pos-server-${tag.removePrefix("v")}.zip\n")
                        path.endsWith("/assets/42") -> respond(artifact)
                        else -> respond("unexpected ${request.url}", HttpStatusCode.NotFound)
                    }
                },
            )
        return listOf(
            module {
                single { TokenCipher(TokenCipher.generateKeyBase64()) }
                single { GithubReleaseClient(http) }
                single { UpdateStager(staging) }
                single { ClientArtifactStore(clients, get()) }
            },
        )
    }

    private suspend fun HttpClient.putToken(
        bearer: String,
        value: String,
    ): HttpResponse =
        put("/api/update/token") {
            bearerAuth(bearer)
            setBody(TextContent("""{"token":"$value"}""", ContentType.Application.Json))
        }

    @Test
    fun `token PUT seals it and shows only state and the last four characters, DELETE clears it and is idempotent`() =
        testDbApp(setupData = { it.seed.admin() }, overrides = fakeUpdateSource("v99.0.0")) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val stored = client.putToken(token, "github_pat_11ABCDEFG_supersecret1234")

            assertEquals(HttpStatusCode.OK, stored.status, stored.bodyAsText())
            assertEquals("SET", obj(stored.bodyAsText()).getValue("tokenState").jsonPrimitive.content)
            assertTrue(
                obj(stored.bodyAsText())
                    .getValue("tokenPreview")
                    .jsonPrimitive.content
                    .endsWith("1234"),
            )
            assertFalse(stored.bodyAsText().contains("supersecret"))

            repeat(2) {
                val cleared = client.delete("/api/update/token") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
                assertEquals("NONE", obj(cleared.bodyAsText()).getValue("tokenState").jsonPrimitive.content)
            }
            assertTrue(requests.isEmpty(), "storing a token must not ask GitHub anything: $requests")
        }

    @Test
    fun `token PUT answers 400 for a blank token and 409 while no key is provisioned`() {
        testDbApp(setupData = { it.seed.admin() }, overrides = fakeUpdateSource("v99.0.0")) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            assertEquals(HttpStatusCode.BadRequest, client.putToken(token, "  ").status)
        }
        testDbApp(setupData = { it.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.putToken(token, "github_pat_x")
            assertEquals(HttpStatusCode.Conflict, res.status, res.bodyAsText())
            assertTrue(res.bodyAsText().contains("UPDATE_TOKEN_KEY"), res.bodyAsText())
        }
    }

    @Test
    fun `check records a found release and downloads nothing`() =
        testDbApp(setupData = { it.seed.admin() }, overrides = fakeUpdateSource("v99.0.0")) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.post("/api/update/check") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertTrue(
                body
                    .getValue("summary")
                    .jsonPrimitive.content
                    .contains("99.0.0"),
                res.bodyAsText(),
            )
            val status = body.getValue("status").jsonObject
            assertEquals("99.0.0", status.getValue("availableVersion").jsonPrimitive.content)
            assertFalse(status.getValue("staged").jsonPrimitive.boolean)
            assertTrue(requests.none { it.contains("/assets/") }, "a check downloads nothing: $requests")
            assertEquals(emptyList(), staging.listFiles().orEmpty().toList())
        }

    @Test
    fun `check reports an older release as up to date and a rejected request as a recorded outcome, never an error`() {
        testDbApp(setupData = { it.seed.admin() }, overrides = fakeUpdateSource("v0.0.1")) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.post("/api/update/check") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            assertTrue(
                obj(res.bodyAsText())
                    .getValue("summary")
                    .jsonPrimitive.content
                    .contains("up to date"),
                res.bodyAsText(),
            )
        }
        testDbApp(setupData = { it.seed.admin() }, overrides = fakeUpdateSource("v99.0.0", HttpStatusCode.Unauthorized)) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.post("/api/update/check") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            assertTrue(
                obj(res.bodyAsText())
                    .getValue("summary")
                    .jsonPrimitive.content
                    .contains("rejected"),
                res.bodyAsText(),
            )
        }
    }

    @Test
    fun `stage downloads, verifies against SHA256SUMS and puts the archive in the staging folder without installing`() =
        testDbApp(setupData = { it.seed.admin() }, overrides = fakeUpdateSource("v99.0.0")) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.post("/api/update/stage") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertTrue(
                body
                    .getValue("summary")
                    .jsonPrimitive.content
                    .contains("staged, not applied"),
                res.bodyAsText(),
            )
            assertTrue(
                body
                    .getValue("status")
                    .jsonObject
                    .getValue("staged")
                    .jsonPrimitive.boolean,
            )
            val stagedFiles = staging.walkTopDown().filter { it.isFile }.toList()
            assertEquals(1, stagedFiles.size, "$stagedFiles")
            assertEquals(artifact.toList(), stagedFiles.single().readBytes().toList())
            assertTrue(requests.all { it.contains("/repos/") }, "only the fake GitHub API was addressed: $requests")
        }

    @Test
    fun `stage with nothing newer stages nothing, and the unauthorized and forbidden callers are refused`() =
        testDbApp(
            setupData = {
                it.seed.admin()
                it.seed.manager()
            },
            overrides = fakeUpdateSource("v0.0.1"),
        ) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val res = client.post("/api/update/stage") { bearerAuth(admin) }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            assertTrue(
                obj(res.bodyAsText())
                    .getValue("summary")
                    .jsonPrimitive.content
                    .contains("up to date"),
            )
            assertEquals(emptyList(), staging.walkTopDown().filter { it.isFile }.toList())

            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/update/check").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/update/stage").status)
            val manager = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/update/check") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/update/stage") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/update/status").status)
        }
}
