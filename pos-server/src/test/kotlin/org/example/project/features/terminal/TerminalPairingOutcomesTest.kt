package org.example.project.features.terminal

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.terminal.TerminalDto
import org.example.project.core.error.ProblemDetail
import org.example.project.features.terminal.data.service.BrowserStationPolicy
import org.example.project.features.terminal.data.service.TerminalCapabilityResolver
import org.example.project.features.terminal.data.service.TerminalServiceImpl
import org.example.project.features.terminal.domain.models.TerminalPairingCodeRecord
import org.example.project.features.terminal.domain.repository.TerminalPairingCodeRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.service.TerminalFiscalGateway
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.operationAuditor
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What POST /api/v1/terminals/pair really answers (E2E-2026-09-18: its KDoc — the OpenAPI source —
 * documented 404/409, the route answers 400). The §14a check "an expired code is refused with a
 * message naming expiry" could not be run live, so it is pinned here. On TestDb.
 */
@Tag("testdb")
class TerminalPairingOutcomesTest {
    private suspend fun HttpClient.mintCode(token: String): String {
        val id =
            post("/api/v1/terminals") {
                bearerAuth(token)
                setBody(TextContent("""{"name":"Pair","role":"CASHIER"}""", ContentType.Application.Json))
            }.bodyAsText()
                .let { Regex(""""id":\s*(\d+)""").find(it)!!.groupValues[1] }
        return post("/api/v1/terminals/$id/pairing-code") { bearerAuth(token) }
            .bodyAsText()
            .let { Regex(""""code":\s*"(\d{6})"""").find(it)!!.groupValues[1] }
    }

    private suspend fun HttpClient.pair(
        code: String,
        deviceId: String,
    ): HttpResponse =
        post("/api/v1/terminals/pair") {
            setBody(TextContent("""{"code":"$code","deviceId":"$deviceId"}""", ContentType.Application.Json))
        }

    @Test
    fun `an expired code is refused with a message naming expiry`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val code = client.mintCode(token)
            db.seed.rows.update("terminal_pairing_codes", mapOf("expires_at" to LocalDateTime.parse("2020-01-01T00:00:00")), mapOf("code" to code))

            val response = client.pair(code, "dev-PAIR-EXPIRED")

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            val problem = testJson.decodeFromString(ProblemDetail.serializer(), response.bodyAsText())
            assertEquals("PAIRING_CODE_EXPIRED", problem.code)
            assertTrue(problem.detail!!.contains("expired"), problem.detail)
        }

    @Test
    fun `a code that was already used is PAIRING_CODE_INVALID`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val code = client.mintCode(token)
            assertEquals(HttpStatusCode.OK, client.pair(code, "dev-PAIR-FIRST").status)

            val response = client.pair(code, "dev-PAIR-SECOND")

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals("PAIRING_CODE_INVALID", testJson.decodeFromString(ProblemDetail.serializer(), response.bodyAsText()).code)
        }

    @Test
    fun `two devices redeeming one code at once - one pairs, the other is PAIRING_CODE_INVALID`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            // Slice D decision 6: both redemptions pass both validations (the barrier holds each at
            // its two code lookups until the other arrives), so only the single-use UPDATE in SQL
            // can stop the second one from binding too.
            val token = TestAuthHelper.loginAsAdmin(client)
            val code = client.mintCode(token)
            val consumed = AtomicInteger()
            val service = db.racingPairingService(CyclicBarrier(2), consumed)

            val outcomes =
                coroutineScope {
                    listOf("dev-RACE-A", "dev-RACE-B")
                        .map { deviceId ->
                            async(Dispatchers.IO) {
                                deviceId to runCatching { service.pairDevice(TerminalDto.PairDeviceRequestDto(code = code, deviceId = deviceId)) }
                            }
                        }.awaitAll()
                }

            val winners = outcomes.filter { it.second.isSuccess }
            assertEquals(1, winners.size, "exactly one redemption may pair: $outcomes")
            val loser = outcomes.single { it.second.isFailure }.second.exceptionOrNull()
            assertEquals("PAIRING_CODE_INVALID", (loser as? PosException)?.code?.name, "loser: $loser")
            assertEquals(1, consumed.get(), "the code is consumed exactly once")
            val codeRow = db.sql.rows("SELECT terminal_id, consumed_at FROM terminal_pairing_codes WHERE code = ?", code).single()
            assertNotNull(codeRow["consumed_at"], "the code is consumed")
            val boundDevice = db.sql.string("SELECT device_id FROM terminals WHERE id = ?", codeRow["terminal_id"])
            assertEquals(winners.single().first, boundDevice, "the terminal is bound to the winner")
        }

    /**
     * The server's own terminal service, except that every code lookup waits at [barrier] for the
     * other redemption, and [consumed] counts the `markConsumed` calls that consumed the code.
     */
    private fun TestDbScope.racingPairingService(
        barrier: CyclicBarrier,
        consumed: AtomicInteger,
    ): TerminalServiceImpl {
        val koin = GlobalContext.get()
        val real = koin.get<TerminalPairingCodeRepository>()
        val racing =
            object : TerminalPairingCodeRepository by real {
                override fun findUnconsumedByCode(code: String): TerminalPairingCodeRecord? {
                    barrier.await(10, TimeUnit.SECONDS)
                    return real.findUnconsumedByCode(code)
                }

                override fun markConsumed(
                    id: Long,
                    consumedAt: LocalDateTime,
                ): Boolean = real.markConsumed(id, consumedAt).also { if (it) consumed.incrementAndGet() }
            }
        val config = koin.get<IShopConfigurationManager>()
        return TerminalServiceImpl(
            repository = koin.get<TerminalRepository>(),
            pairingCodeRepository = racing,
            fiscalGateway = koin.get<TerminalFiscalGateway>(),
            configManager = config,
            capabilityResolver = koin.get<TerminalCapabilityResolver>(),
            browserStationPolicy = BrowserStationPolicy(config),
            tx = engine.transactor,
            auditor = operationAuditor(),
        )
    }
}
