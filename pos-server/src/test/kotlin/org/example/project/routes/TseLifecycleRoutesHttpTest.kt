package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.features.tse.data.provider.unavailable.UnavailableTseAdminProvider
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.testutils.FakeTseAdminProvider
import org.example.project.testutils.FakeTseSignProvider
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of the TSE maintenance and lifecycle commands: self test, time update, factory reset, restart,
 * decommission, CSP export disable and the bundled firmware update.
 *
 * Several of these are destructive on a real device. Here the device is ALWAYS a test double bound over the real
 * provider — [FakeTseAdminProvider] (and [FakeTseSignProvider] for the restart's reconnect), or the production
 * [UnavailableTseAdminProvider] for the 424 — so no test can reach the SDK or hardware. The 423 (locked Admin
 * sitting) and the self test's 409 (no registered client) are decided inside the real local provider and are not
 * reachable without hardware; they are not asserted here.
 */
@Tag("testdb")
class TseLifecycleRoutesHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun withDevice(
        device: TseAdminProvider,
        signer: TseSignProvider = FakeTseSignProvider(),
        block: suspend (client: HttpClient, token: String) -> Unit,
    ) = testDbApp(
        setupData = { db -> db.seed.admin() },
        overrides =
            listOf(
                module {
                    single<TseAdminProvider> { device }
                    single<TseSignProvider> { signer }
                },
            ),
    ) { client, _ -> block(client, TestAuthHelper.loginAsAdmin(client)) }

    private suspend fun HttpClient.command(
        path: String,
        token: String?,
    ): HttpResponse = post(path) { token?.let { bearerAuth(it) } }

    private fun healthy(healthy: Boolean) =
        TseDto.HealthCheckResultDto(
            healthy = healthy,
            initialized = true,
            validTime = true,
            passedSelfTest = healthy,
            remainingSignatures = 1_000_000L,
            availableCapacity = 1_000_000L,
        )

    @Test
    fun `self test runs for the default client and reports the outcome`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.command("/api/tse/selftest", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["success"]!!.jsonPrimitive.boolean)
            assertEquals("Self test passed", json["message"]!!.jsonPrimitive.content)
            assertEquals(42L, json["durationMs"]!!.jsonPrimitive.long)
            assertEquals(listOf("selfTest(null)"), device.calls)
        }
    }

    @Test
    fun `time update reports the device time`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.command("/api/tse/updatetime", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["success"]!!.jsonPrimitive.boolean)
            assertEquals(1_800_000_000L, json["tseTimestamp"]!!.jsonPrimitive.long)
            assertEquals(listOf("updateTime"), device.calls)
        }
    }

    @Test
    fun `factory reset, decommission and CSP export disable answer the device's result`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val expected =
                listOf(
                    Triple("/api/tse/factory-reset", "factoryReset", "Factory reset done"),
                    Triple("/api/tse/decommission", "decommission", "Decommissioned"),
                    Triple("/api/tse/csp-export/disable", "disableExportIfCspTestFails", "CSP test passed, export stays enabled"),
                )
            for ((path, call, message) in expected) {
                val response = client.command(path, token)
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.OK, response.status, "$path: $body")
                val json = obj(body)
                assertTrue(json["success"]!!.jsonPrimitive.boolean, path)
                assertEquals(message, json["message"]!!.jsonPrimitive.content, path)
                assertEquals(call, device.calls.last(), path)
            }
            assertEquals(3, device.calls.size, "each command reached the double exactly once: ${device.calls}")
        }
    }

    @Test
    fun `bundled firmware update reports both versions`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.command("/api/tse/firmware-apply-bundled", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["success"]!!.jsonPrimitive.boolean)
            assertEquals("5.9.0", json["previousVersion"]!!.jsonPrimitive.content)
            assertEquals("5.10.2", json["newVersion"]!!.jsonPrimitive.content)
            assertEquals(listOf("applyBundledFirmwareUpdate"), device.calls)
        }
    }

    /** Takes ~10 s: the route waits for the connector before it reconnects. */
    @Test
    fun `restart reconnects and reports a healthy TSE`() {
        val device = FakeTseAdminProvider()
        val signer = FakeTseSignProvider(restartAnswer = healthy(true))
        withDevice(device, signer) { client, token ->
            val response = client.command("/api/tse/restart", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertTrue(obj(body)["success"]!!.jsonPrimitive.boolean, body)
            assertEquals("TSE server restarted and connection re-established", obj(body)["message"]!!.jsonPrimitive.content)
            assertEquals(listOf("restartServer"), device.calls)
            assertEquals(1, signer.restarts.get())
        }
    }

    /**
     * A restart command the device cannot take (no SDK) is swallowed, and an unhealthy reconnect is still a 200 whose
     * body says it is not healthy yet. Takes ~10 s.
     */
    @Test
    fun `restart with an unreachable device and an unhealthy reconnect answers 200 with success false`() {
        val signer = FakeTseSignProvider(restartAnswer = healthy(false))
        withDevice(UnavailableTseAdminProvider(), signer) { client, token ->
            val response = client.command("/api/tse/restart", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertFalse(obj(body)["success"]!!.jsonPrimitive.boolean, body)
            assertEquals(1, signer.restarts.get())
        }
    }

    /** A failure of the restart sequence itself is the documented 500. Takes ~10 s. */
    @Test
    fun `restart whose reconnect fails is a 500 with success false`() {
        val signer = FakeTseSignProvider(restartFailure = IllegalStateException("reconnect exploded"))
        withDevice(FakeTseAdminProvider(), signer) { client, token ->
            val response = client.command("/api/tse/restart", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.InternalServerError, response.status, body)
            assertFalse(obj(body)["success"]!!.jsonPrimitive.boolean, body)
            assertTrue(obj(body)["message"]!!.jsonPrimitive.content.contains("reconnect exploded"), body)
        }
    }

    @Test
    fun `every lifecycle command is a 424 TSE_UNREACHABLE on a server without the SDK`() =
        withDevice(UnavailableTseAdminProvider()) { client, token ->
            for (path in COMMANDS - "/api/tse/restart") {
                val response = client.command(path, token)
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.FailedDependency, response.status, "$path: $body")
                assertEquals("TSE_UNREACHABLE", obj(body)["code"]!!.jsonPrimitive.content, "$path: $body")
            }
        }

    @Test
    fun `permissions - no token is 401, a manager and a cashier are 403, and nothing reaches the device`() {
        val device = FakeTseAdminProvider()
        val signer = FakeTseSignProvider(restartAnswer = healthy(true))
        testDbApp(
            setupData = { db ->
                db.seed.manager()
                db.seed.cashier()
            },
            overrides =
                listOf(
                    module {
                        single<TseAdminProvider> { device }
                        single<TseSignProvider> { signer }
                    },
                ),
        ) { client, _ ->
            val manager = TestAuthHelper.loginAsManager(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            for (path in COMMANDS) {
                assertEquals(HttpStatusCode.Unauthorized, client.command(path, null).status, path)
                assertEquals(HttpStatusCode.Forbidden, client.command(path, manager).status, "manager $path")
                assertEquals(HttpStatusCode.Forbidden, client.command(path, cashier).status, "cashier $path")
            }
            assertEquals(emptyList(), device.calls)
            assertEquals(0, signer.restarts.get())
        }
    }

    private companion object {
        val COMMANDS =
            listOf(
                "/api/tse/selftest",
                "/api/tse/updatetime",
                "/api/tse/factory-reset",
                "/api/tse/restart",
                "/api/tse/decommission",
                "/api/tse/csp-export/disable",
                "/api/tse/firmware-apply-bundled",
            )
    }
}
