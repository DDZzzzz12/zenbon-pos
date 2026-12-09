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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.error.PosErrorCode
import org.example.project.features.tse.data.provider.unavailable.UnavailableTseAdminProvider
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.session.TseAdminSession
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.FakeTseAdminProvider
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of the in-memory TSE Admin sitting: `POST /api/tse/admin/unlock`, `POST /api/tse/admin/lock` and
 * `GET /api/tse/admin/status`. The PIN check is one read-only `listClients` on a test double; [TseAdminSession] is
 * process-wide, so every test starts and ends locked.
 */
@Tag("testdb")
class TseAdminSessionRoutesHttpTest {
    @BeforeEach
    fun lockBefore() = TseAdminSession.clear()

    @AfterEach
    fun lockAfter() = TseAdminSession.clear()

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun withDevice(
        device: TseAdminProvider,
        block: suspend (client: HttpClient, token: String) -> Unit,
    ) = testDbApp(
        setupData = { db -> db.seed.admin() },
        overrides = listOf(module { single<TseAdminProvider> { device } }),
    ) { client, _ -> block(client, TestAuthHelper.loginAsAdmin(client)) }

    private suspend fun HttpClient.unlock(
        token: String?,
        body: String,
    ): HttpResponse =
        post("/api/tse/admin/unlock") {
            token?.let { bearerAuth(it) }
            setBody(TextContent(body, ContentType.Application.Json))
        }

    private suspend fun HttpClient.status(token: String): JsonObject = obj(get("/api/tse/admin/status") { bearerAuth(token) }.bodyAsText())

    private val idleTimeoutSeconds = TseAdminSession.IDLE_TIMEOUT_MS / 1000

    @Test
    fun `status of a fresh server is locked and names the idle timeout`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.get("/api/tse/admin/status") { bearerAuth(token) }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertFalse(obj(body)["unlocked"]!!.jsonPrimitive.boolean)
            assertEquals(idleTimeoutSeconds, obj(body)["idleTimeoutSeconds"]!!.jsonPrimitive.long)
        }

    @Test
    fun `a PIN the device accepts unlocks, status then reports unlocked`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.unlock(token, """{"pass":"54321"}""")
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertTrue(obj(body)["unlocked"]!!.jsonPrimitive.boolean)
            assertEquals(idleTimeoutSeconds, obj(body)["idleTimeoutSeconds"]!!.jsonPrimitive.long)
            assertEquals(listOf("listClients"), device.calls, "the PIN is checked with one read-only admin call")
            assertTrue(client.status(token)["unlocked"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun `a PIN the device refuses is a 422 TSE_INVALID_PIN and administration stays locked`() {
        val device =
            FakeTseAdminProvider().apply {
                listClientsFailure =
                    PosException(
                        code = PosErrorCode.TSE_OPERATION_REJECTED,
                        httpStatus = HttpStatusCode.UnprocessableEntity,
                        message = "TSE rejected the operation: WORM_ERROR_AUTHENTICATION_FAILED",
                    )
            }
        withDevice(device) { client, token ->
            val response = client.unlock(token, """{"pass":"00000"}""")
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status, body)
            assertEquals("TSE_INVALID_PIN", obj(body)["code"]!!.jsonPrimitive.content, body)
            assertFalse(client.status(token)["unlocked"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun `a blank PIN is a 400 and never reaches the device`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.unlock(token, """{"pass":"  "}""")
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(emptyList(), device.calls)
            assertFalse(client.status(token)["unlocked"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun `a missing PIN field is a 400`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.unlock(token, "{}")
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(emptyList(), device.calls)
        }
    }

    @Test
    fun `lock clears the sitting and logs Admin out on the device`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            assertEquals(HttpStatusCode.OK, client.unlock(token, """{"pass":"54321"}""").status)

            val response = client.post("/api/tse/admin/lock") { bearerAuth(token) }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertFalse(obj(body)["unlocked"]!!.jsonPrimitive.boolean)
            assertEquals("logoutAdmin", device.calls.last())
            assertFalse(client.status(token)["unlocked"]!!.jsonPrimitive.boolean)
        }
    }

    /** The device logout is best-effort: a device that cannot be reached must not fail the lock. */
    @Test
    fun `lock still answers 200 when the device logout fails`() =
        withDevice(UnavailableTseAdminProvider()) { client, token ->
            val response = client.post("/api/tse/admin/lock") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertFalse(obj(response.bodyAsText())["unlocked"]!!.jsonPrimitive.boolean)
        }

    @Test
    fun `permissions - no token is 401, a manager and a cashier are 403`() {
        val device = FakeTseAdminProvider()
        testDbApp(
            setupData = { db ->
                db.seed.manager()
                db.seed.cashier()
            },
            overrides = listOf(module { single<TseAdminProvider> { device } }),
        ) { client, _ ->
            val manager = TestAuthHelper.loginAsManager(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.Unauthorized, client.unlock(null, """{"pass":"54321"}""").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/tse/admin/lock").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tse/admin/status").status)
            for ((who, token) in listOf("manager" to manager, "cashier" to cashier)) {
                assertEquals(HttpStatusCode.Forbidden, client.unlock(token, """{"pass":"54321"}""").status, who)
                assertEquals(HttpStatusCode.Forbidden, client.post("/api/tse/admin/lock") { bearerAuth(token) }.status, who)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/tse/admin/status") { bearerAuth(token) }.status, who)
            }
            assertEquals(emptyList(), device.calls, "a refused caller never reaches the device")
            assertFalse(TseAdminSession.isUnlocked())
        }
    }
}
