package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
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
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.features.tse.data.provider.unavailable.UnavailableTseAdminProvider
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.verification.TseExportDirectory
import org.example.project.testutils.FakeTseAdminProvider
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of the TSE log exports and reads: full, incremental, time- and transaction-filtered, the size
 * estimate, the LCM export and log-entry browsing.
 *
 * The device is a test double ([FakeTseAdminProvider], or the production [UnavailableTseAdminProvider] for the 424),
 * and the TSE export folder is bound to a JUnit temp dir, so nothing is written outside it.
 */
@Tag("testdb")
class TseExportRoutesHttpTest {
    @TempDir
    lateinit var tempDir: File

    private val exportFolder: File get() = File(tempDir, "datev/tse")

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    /** The real [TseExportDirectory], reading its base from a configuration that names [tempDir]. */
    private fun exportDirectory(): TseExportDirectory {
        val base = File(tempDir, "datev").path
        val config =
            Proxy.newProxyInstance(
                IShopConfigurationManager::class.java.classLoader,
                arrayOf(IShopConfigurationManager::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getRestoredPathsPendingReview" -> emptyMap<Any, Any>()
                    "getDatevXmlExportPath" -> base
                    else -> throw NotImplementedError("IShopConfigurationManager.${method.name} is not used here")
                }
            } as IShopConfigurationManager
        return TseExportDirectory(config)
    }

    private fun withDevice(
        device: TseAdminProvider,
        block: suspend (client: HttpClient, token: String) -> Unit,
    ) {
        val directory = exportDirectory()
        testDbApp(
            setupData = { db -> db.seed.admin() },
            overrides =
                listOf(
                    module {
                        single<TseAdminProvider> { device }
                        single { directory }
                    },
                ),
        ) { client, _ -> block(client, TestAuthHelper.loginAsAdmin(client)) }
    }

    private suspend fun HttpClient.postJson(
        path: String,
        token: String?,
        body: String = "{}",
    ): HttpResponse =
        post(path) {
            token?.let { bearerAuth(it) }
            setBody(TextContent(body, ContentType.Application.Json))
        }

    private suspend fun assertProblem(
        response: HttpResponse,
        context: String,
        status: HttpStatusCode,
        code: String,
    ) {
        val body = response.bodyAsText()
        assertEquals(status, response.status, "$context: $body")
        assertEquals(code, obj(body)["code"]!!.jsonPrimitive.content, "$context: $body")
    }

    // ---- full ----

    @Test
    fun `full export writes into the configured TSE export folder`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.postJson("/api/tse/export/full", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["success"]!!.jsonPrimitive.boolean)
            assertEquals("FULL", json["exportType"]!!.jsonPrimitive.content)
            assertEquals("full.tar", json["fileName"]!!.jsonPrimitive.content)
            assertEquals(listOf("exportFull(${exportFolder.path})"), device.calls)
            assertTrue(File(exportFolder, "full.tar").isFile)
            assertFalse(File(exportFolder, "full.tar.json").exists(), "a full export gets no filter sidecar")
        }
    }

    // ---- incremental ----

    @Test
    fun `incremental export hands state, size cap and output path to the device`() {
        val device = FakeTseAdminProvider()
        val out = File(tempDir, "custom").path
        withDevice(device) { client, token ->
            val response =
                client.postJson(
                    "/api/tse/export/incremental",
                    token,
                    """{"outputPath":"$out","lastState":"state-1","maxExportSize":4096}""",
                )
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertEquals("INCREMENTAL", json["exportType"]!!.jsonPrimitive.content)
            assertEquals("state-2", json["newState"]!!.jsonPrimitive.content)
            assertEquals(listOf("exportIncremental($out,state-1,4096)"), device.calls)
        }
    }

    @Test
    fun `incremental export without an output path uses the export folder`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.postJson("/api/tse/export/incremental", token, "{}")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(listOf("exportIncremental(${exportFolder.path},null,0)"), device.calls)
        }
    }

    @Test
    fun `incremental export with a malformed body is a 400 and never reaches the device`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.postJson("/api/tse/export/incremental", token, """{"maxExportSize":"lots"}""")
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(emptyList(), device.calls)
        }
    }

    // ---- time-filtered ----

    @Test
    fun `time-filtered export by instants passes the range and records the filter beside the TAR`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response =
                client.postJson(
                    "/api/tse/export/time-filtered",
                    token,
                    """{"startDate":1780000000000,"endDate":1780086399999}""",
                )
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertEquals("TIME_FILTERED", obj(body)["exportType"]!!.jsonPrimitive.content)
            assertEquals(listOf("exportTimeFiltered(${exportFolder.path},1780000000000,1780086399999,null)"), device.calls)

            val sidecar = obj(File(exportFolder, "time.tar.json").readText())
            assertEquals("time.tar", sidecar["fileName"]!!.jsonPrimitive.content)
            assertEquals(1_780_000_000_000L, sidecar["startEpochMillis"]!!.jsonPrimitive.long)
            assertEquals(1_780_086_399_999L, sidecar["endEpochMillis"]!!.jsonPrimitive.long)
            assertTrue(sidecar["clientId"] == null || sidecar["clientId"] is JsonNull, "no client = all clients: $sidecar")
        }
    }

    @Test
    fun `time-filtered export by days covers both whole days`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response =
                client.postJson("/api/tse/export/time-filtered", token, """{"startDay":"2026-09-01","endDay":"2026-09-02"}""")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val call = device.calls.single()
            val (start, end) =
                call
                    .removeSuffix(",null)")
                    .split(",")
                    .takeLast(2)
                    .map(String::toLong)
            assertEquals(2 * 86_400_000L - 1, end - start, call)
        }
    }

    @Test
    fun `time-filtered export with neither date form is a 400`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.postJson("/api/tse/export/time-filtered", token, "{}")
            assertProblem(response, "request", HttpStatusCode.BadRequest, "VALIDATION_FAILED")
            assertEquals(emptyList(), device.calls)
        }
    }

    @Test
    fun `time-filtered export with the end before the start is a 400`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response =
                client.postJson("/api/tse/export/time-filtered", token, """{"startDay":"2026-09-02","endDay":"2026-09-01"}""")
            assertProblem(response, "request", HttpStatusCode.BadRequest, "VALIDATION_FAILED")
            assertEquals(emptyList(), device.calls)
        }
    }

    @Test
    fun `time-filtered export with a malformed day is a 400`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response =
                client.postJson("/api/tse/export/time-filtered", token, """{"startDay":"01.09.2026","endDay":"2026-09-01"}""")
            assertProblem(response, "request", HttpStatusCode.BadRequest, "VALIDATION_FAILED")
            assertEquals(emptyList(), device.calls)
        }
    }

    // ---- transaction-filtered ----

    @Test
    fun `transaction-filtered export passes the range and a TSE-listed client and records the filter`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response =
                client.postJson(
                    "/api/tse/export/transaction-filtered",
                    token,
                    """{"startTransaction":10,"endTransaction":20,"clientId":"TER-002"}""",
                )
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertEquals("TRANSACTION_FILTERED", obj(body)["exportType"]!!.jsonPrimitive.content)
            assertEquals("exportTransactionFiltered(${exportFolder.path},10,20,TER-002)", device.calls.last())

            val sidecar = obj(File(exportFolder, "transactions.tar.json").readText())
            assertEquals("TER-002", sidecar["clientId"]!!.jsonPrimitive.content)
            assertEquals(10L, sidecar["startTransaction"]!!.jsonPrimitive.long)
            assertEquals(20L, sidecar["endTransaction"]!!.jsonPrimitive.long)
        }
    }

    @Test
    fun `transaction-filtered export with the end before the start is a 400`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response =
                client.postJson("/api/tse/export/transaction-filtered", token, """{"startTransaction":20,"endTransaction":10}""")
            assertProblem(response, "request", HttpStatusCode.BadRequest, "VALIDATION_FAILED")
            assertEquals(emptyList(), device.calls)
        }
    }

    @Test
    fun `transaction-filtered export without the range is a 400`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.postJson("/api/tse/export/transaction-filtered", token, """{"startTransaction":1}""")
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(emptyList(), device.calls)
        }
    }

    // ---- size ----

    @Test
    fun `export size sizes a full export, and an incremental one when lastState is given`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val full = client.get("/api/tse/export/size") { bearerAuth(token) }
            val fullJson = obj(full.bodyAsText())
            assertEquals(HttpStatusCode.OK, full.status, full.bodyAsText())
            assertEquals(2048L, fullJson["fullExportSizeBytes"]!!.jsonPrimitive.long)
            assertFalse(fullJson["hasStateForIncremental"]!!.jsonPrimitive.boolean)

            val incremental = client.get("/api/tse/export/size?lastState=state-1") { bearerAuth(token) }
            val incJson = obj(incremental.bodyAsText())
            assertEquals(HttpStatusCode.OK, incremental.status, incremental.bodyAsText())
            assertEquals(512L, incJson["incrementalExportSizeBytes"]!!.jsonPrimitive.long)
            assertTrue(incJson["hasStateForIncremental"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("getExportSize(null)", "getExportSize(state-1)"), device.calls)
        }
    }

    // ---- LCM ----

    @Test
    fun `LCM export reports format and file`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.postJson("/api/tse/export/lcm", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["success"]!!.jsonPrimitive.boolean)
            assertEquals("v1", json["formatVersion"]!!.jsonPrimitive.content)
            assertEquals("/fake/lcm.bin", json["filePath"]!!.jsonPrimitive.content)
        }

    // ---- browse ----

    @Test
    fun `browse reads a window of log entries`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.postJson("/api/tse/entries/browse", token, """{"direction":"byId","entryId":7,"count":5}""")
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            val entry = json["entries"]!!.jsonArray.single().jsonObject
            assertEquals(7L, entry["id"]!!.jsonPrimitive.long)
            assertEquals("TRANSACTION", entry["type"]!!.jsonPrimitive.content)
            assertEquals(1, json["totalCount"]!!.jsonPrimitive.int)
            assertEquals(listOf("browseEntries(byId,7,5)"), device.calls)
        }
    }

    @Test
    fun `browse with invalid parameters is a 400 and never reaches the device`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            for (bad in listOf("""{"direction":"sideways"}""", """{"direction":"byId"}""", """{"count":0}""", """{"count":101}""")) {
                val response = client.postJson("/api/tse/entries/browse", token, bad)
                assertProblem(response, bad, HttpStatusCode.BadRequest, "VALIDATION_FAILED")
            }
            assertEquals(emptyList(), device.calls)
        }
    }

    // ---- no SDK ----

    @Test
    fun `every export is a 424 TSE_UNREACHABLE on a server without the SDK`() =
        withDevice(UnavailableTseAdminProvider()) { client, token ->
            val posts =
                listOf(
                    "/api/tse/export/full" to "{}",
                    "/api/tse/export/incremental" to "{}",
                    "/api/tse/export/time-filtered" to """{"startDay":"2026-09-01","endDay":"2026-09-01"}""",
                    "/api/tse/export/transaction-filtered" to """{"startTransaction":1,"endTransaction":5}""",
                    "/api/tse/export/lcm" to "{}",
                    "/api/tse/entries/browse" to "{}",
                )
            for ((path, body) in posts) {
                val response = client.postJson(path, token, body)
                assertProblem(response, path, HttpStatusCode.FailedDependency, "TSE_UNREACHABLE")
            }
            val size = client.get("/api/tse/export/size") { bearerAuth(token) }
            assertProblem(size, "size", HttpStatusCode.FailedDependency, "TSE_UNREACHABLE")
            assertEquals(emptyList(), exportFolder.listFiles().orEmpty().toList(), "a refused export leaves nothing behind")
        }

    // ---- permissions ----

    @Test
    fun `permissions - no token is 401, a manager and a cashier are 403`() {
        val device = FakeTseAdminProvider()
        val directory = exportDirectory()
        testDbApp(
            setupData = { db ->
                db.seed.manager()
                db.seed.cashier()
            },
            overrides =
                listOf(
                    module {
                        single<TseAdminProvider> { device }
                        single { directory }
                    },
                ),
        ) { client, _ ->
            val manager = TestAuthHelper.loginAsManager(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            val posts =
                listOf(
                    "/api/tse/export/incremental",
                    "/api/tse/export/time-filtered",
                    "/api/tse/export/transaction-filtered",
                    "/api/tse/export/lcm",
                    "/api/tse/entries/browse",
                    "/api/tse/export/full",
                )
            for (path in posts) {
                assertEquals(HttpStatusCode.Unauthorized, client.postJson(path, null).status, path)
                assertEquals(HttpStatusCode.Forbidden, client.postJson(path, manager).status, "manager $path")
                assertEquals(HttpStatusCode.Forbidden, client.postJson(path, cashier).status, "cashier $path")
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tse/export/size").status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/tse/export/size") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/tse/export/size") { bearerAuth(cashier) }.status)
            assertEquals(emptyList(), device.calls, "a refused caller never reaches the device")
        }
    }
}
