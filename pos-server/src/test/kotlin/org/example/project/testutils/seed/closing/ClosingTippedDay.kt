package org.example.project.testutils.seed.closing

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.firstShop
import java.util.UUID

/**
 * `testutils.TippedDayFixture` on [TestSeed] in full (step 5 S4h): [SeededTippedDay] (the seeding, selling, closing,
 * Geldtransit and funding the fiscal goldens use) plus what only the Z-Bon and Kassenbuch tests call —
 * [leaveTableOpen], [openPeriodTips], [payOut], [reverse], [reverseSettlement] and [createBook] — each doing what the
 * H2 fixture's method did, through the production repositories or the HTTP route. A twin rather than an edit of the
 * shared helper (the parallel-safety rule); fold the two together once both callers are on TestDb.
 *
 * Needs [org.example.project.testutils.seed.BootDefaults] first and Koin running for [seed]/[sell].
 */
class ClosingTippedDay(
    private val seed: TestSeed,
    private val deviceId: String,
    private val prefix: String,
) {
    private val day = SeededTippedDay(seed, deviceId, prefix)

    /** waiter key -> employee UUID. */
    val waiters: MutableMap<String, UUID> get() = day.waiters
    val cardPaymentTypeId: Long get() = day.cardPaymentTypeId

    fun seed(sales: List<SeededTippedDay.Sale>) = day.seed(sales)

    fun sell(sale: SeededTippedDay.Sale) = day.sell(sale)

    suspend fun close(client: HttpClient): ZBonDto.ZBonResponseDto = day.close(client)

    suspend fun closeWith(
        client: HttpClient,
        request: ZBonDto.CreateZBonRequestDto,
        username: String = "admin",
    ): HttpResponse = day.closeWith(client, request, username)

    fun routeTakingsToSafe(): Long = day.routeTakingsToSafe(seed.firstShop().shopId)

    fun stopRoutingToSafe() = day.stopRoutingToSafe(seed.firstShop().shopId)

    /** Funds book [cashBookId] (null = the fiscal Ladenkasse) of the first shop with [amount]. */
    fun fund(
        cashBookId: Long?,
        amount: String,
    ) = day.fund(cashBookId, amount, seed.firstShop().shopId)

    /** `GET /api/z-bon/open-period-tips` as [username]. */
    suspend fun openPeriodTips(
        client: HttpClient,
        username: String = "admin",
    ): HttpResponse {
        val token = TestAuthHelper.loginAs(client, username, deviceId = deviceId)
        return client.get("/api/z-bon/open-period-tips") { bearerAuth(token) }
    }

    /**
     * A table left with an un-billed OPEN 20.00 item of the fixture's product at VAT `A` — what refuses a closing with
     * `ZBON_TABLES_OPEN`. (The H2 fixture took `Product.all().first()` and `Vat.all().first()`, which are these two on
     * the seeded day.)
     */
    fun leaveTableOpen() {
        val session = seed.tableWithSession("${prefix}OPEN")
        val product = seed.productByNumber("${prefix}_P")
        seed.orderItem(session.sessionId, product.id, "20.00", seed.defaultVatRates().first())
    }

    /** `POST /api/z-bon/{zBonId}/tip-payouts` as [username]. */
    @Suppress("LongParameterList") // the H2 fixture's signature
    suspend fun payOut(
        client: HttpClient,
        zBonId: Long,
        employeeId: String,
        amount: String,
        username: String = "admin",
        method: TipPayoutMethod = TipPayoutMethod.CASH,
    ): HttpResponse {
        val token = TestAuthHelper.loginAs(client, username, deviceId = deviceId)
        return client.post("/api/z-bon/$zBonId/tip-payouts") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(ZBonDto.CreateTipPayoutRequestDto(employeeId = employeeId, amount = amount, method = method))
        }
    }

    /** `POST /api/z-bon/{zBonId}/tip-payouts/settlements/{payoutId}/reverse` as [username]. */
    suspend fun reverseSettlement(
        client: HttpClient,
        zBonId: Long,
        payoutId: Long,
        reason: String = "doch bar gezahlt",
        username: String = "admin",
    ): HttpResponse {
        val token = TestAuthHelper.loginAs(client, username, deviceId = deviceId)
        return client.post("/api/z-bon/$zBonId/tip-payouts/settlements/$payoutId/reverse") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(ZBonDto.ReverseTipPayoutRequestDto(reason = reason))
        }
    }

    /** `POST /api/z-bon/{zBonId}/tip-payouts/{payoutHeaderId}/reverse` as [username]. */
    suspend fun reverse(
        client: HttpClient,
        zBonId: Long,
        payoutHeaderId: Long,
        reason: String = "falscher Mitarbeiter",
        username: String = "admin",
    ): HttpResponse {
        val token = TestAuthHelper.loginAs(client, username, deviceId = deviceId)
        return client.post("/api/z-bon/$zBonId/tip-payouts/$payoutHeaderId/reverse") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(ZBonDto.ReverseTipPayoutRequestDto(reason = reason))
        }
    }

    /** A non-fiscal, active cash book of the first shop (DATEV 1010), NOT the transfer target; its id. */
    fun createBook(name: String): Long = seed.cashBook(seed.firstShop().shopId, name, isFiscal = false, datevAccount = "1010").id
}
