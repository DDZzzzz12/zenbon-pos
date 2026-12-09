package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.features.tse.data.provider.TseSdkAvailability
import org.example.project.features.tse.data.provider.unavailable.UnavailableTseAdminProvider
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.testutils.FakeTseAdminProvider
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HTTP contract of the read-only TSE device endpoints: status, info, health, flash health, ping, the firmware check,
 * and the client / open-transaction / last-transaction lists.
 *
 * The device is always a test double bound over the real provider: [FakeTseAdminProvider] for the answers, and the
 * production [UnavailableTseAdminProvider] (the provider a server without the Swissbit SDK runs) for the 424 refusal.
 * No test reaches the SDK or hardware.
 */
@Tag("testdb")
class TseStatusRoutesHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun withDevice(
        device: TseAdminProvider,
        block: suspend (client: HttpClient, token: String) -> Unit,
    ) = testDbApp(
        setupData = { db -> db.seed.admin() },
        overrides = listOf(module { single<TseAdminProvider> { device } }),
    ) { client, _ -> block(client, TestAuthHelper.loginAsAdmin(client)) }

    private suspend fun HttpClient.read(
        path: String,
        token: String,
    ): HttpResponse = get(path) { bearerAuth(token) }

    private suspend fun assertSdkMissing(
        response: HttpResponse,
        path: String,
    ) {
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.FailedDependency, response.status, "$path: $body")
        assertEquals("TSE_UNREACHABLE", obj(body)["code"]!!.jsonPrimitive.content, "$path: $body")
    }

    @Test
    fun `status reports the device state`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.read("/api/tse/status", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["connected"]!!.jsonPrimitive.boolean, body)
            assertEquals("NORMAL", json["mode"]!!.jsonPrimitive.content)
            assertEquals("/fake/tse", json["mountPoint"]!!.jsonPrimitive.content)
            assertEquals("INITIALIZED", json["initializationState"]!!.jsonPrimitive.content)
            assertEquals(listOf("getStatus"), device.calls)
        }
    }

    @Test
    fun `info reports serial, capacity as a Long and the derived warnings`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/info", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertEquals(FakeTseAdminProvider.SERIAL_HEX, json["tseSerialNumberHex"]!!.jsonPrimitive.content)
            assertEquals(8_000_000_000L, json["capacity"]!!.jsonPrimitive.long, "capacity above Int.MAX_VALUE survives")
            assertEquals(19_999_923, json["remainingSignatures"]!!.jsonPrimitive.int)
            assertEquals("USB", json["formFactor"]!!.jsonPrimitive.content)
        }

    @Test
    fun `health reports the traffic light`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/health", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["healthy"]!!.jsonPrimitive.boolean)
            assertEquals("HEALTHY", json["health"]!!.jsonPrimitive.content)
            assertEquals(19_999_923L, json["remainingSignatures"]!!.jsonPrimitive.long)
            assertEquals(7_999_987_655L, json["availableCapacity"]!!.jsonPrimitive.long)
        }

    @Test
    fun `flash health reports wear figures`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/flashhealth", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["success"]!!.jsonPrimitive.boolean)
            assertEquals(98, json["percentageRemainingSpareBlocks"]!!.jsonPrimitive.int)
            assertEquals(96, json["percentageRemainingTenYearsDataRetention"]!!.jsonPrimitive.int)
            assertFalse(json["needsReplacement"]!!.jsonPrimitive.boolean)
        }

    @Test
    fun `ping reports an answering device and whether the SDK is present`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/ping", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["available"]!!.jsonPrimitive.boolean, body)
            assertEquals(TseSdkAvailability.isPresent(), json["sdkAvailable"]!!.jsonPrimitive.boolean, body)
        }

    /** A probe, not a command: a server that cannot drive a TSE answers "not available", never an error. */
    @Test
    fun `ping on a server that cannot drive a TSE answers not available instead of failing`() =
        withDevice(UnavailableTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/ping", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            assertFalse(obj(body)["available"]!!.jsonPrimitive.boolean, body)
        }

    @Test
    fun `firmware check reports the bundled update`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/firmware-check", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertTrue(json["updateAvailable"]!!.jsonPrimitive.boolean)
            assertTrue(json["bundledUpdateAvailable"]!!.jsonPrimitive.boolean)
            assertEquals("5.10.2", json["bundledVersion"]!!.jsonPrimitive.content)
        }

    @Test
    fun `clients lists the client ids registered on the device`() =
        withDevice(FakeTseAdminProvider()) { client, token ->
            val response = client.read("/api/tse/clients", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertEquals(listOf("TER-001", "TER-002"), json["clients"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(2, json["count"]!!.jsonPrimitive.int)
        }

    @Test
    fun `transactions lists the open transactions of all clients`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.read("/api/tse/transactions", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertEquals(listOf(41L, 42L), json["transactionNumbers"]!!.jsonArray.map { it.jsonPrimitive.long })
            assertEquals(2, json["count"]!!.jsonPrimitive.int)
            assertEquals(listOf("listTransactions(null)"), device.calls)
        }
    }

    @Test
    fun `last transaction reports number, counter and serial`() {
        val device = FakeTseAdminProvider()
        withDevice(device) { client, token ->
            val response = client.read("/api/tse/last-transaction", token)
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val json = obj(body)
            assertEquals(42L, json["transactionNumber"]!!.jsonPrimitive.long)
            assertEquals(99L, json["signatureCounter"]!!.jsonPrimitive.long)
            assertEquals(FakeTseAdminProvider.SERIAL_HEX, json["serialNumberHex"]!!.jsonPrimitive.content)
            assertEquals("c2ln", json["signatureBase64"]!!.jsonPrimitive.content)
            assertEquals(listOf("lastTransaction(null)"), device.calls)
        }
    }

    @Test
    fun `every device read is a 424 TSE_UNREACHABLE on a server without the SDK`() =
        withDevice(UnavailableTseAdminProvider()) { client, token ->
            for (path in DEVICE_READS) {
                val response = client.read(path, token)
                assertSdkMissing(response, path)
            }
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
            for (path in DEVICE_READS + "/api/tse/ping") {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status, path)
                assertEquals(HttpStatusCode.Forbidden, client.read(path, manager).status, "manager $path")
                assertEquals(HttpStatusCode.Forbidden, client.read(path, cashier).status, "cashier $path")
            }
            assertEquals(emptyList(), device.calls, "a refused caller never reaches the device")
        }
    }

    private companion object {
        val DEVICE_READS =
            listOf(
                "/api/tse/status",
                "/api/tse/info",
                "/api/tse/health",
                "/api/tse/flashhealth",
                "/api/tse/firmware-check",
                "/api/tse/clients",
                "/api/tse/transactions",
                "/api/tse/last-transaction",
            )
    }
}
