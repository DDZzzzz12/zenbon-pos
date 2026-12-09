package org.example.project.testutils.seed

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.testJson
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `TippedDayFixture` on [TestSeed]: a day with employee tips (TrinkgeldAN), closed by the real services — bills through
 * [BillService], the closing through `POST /api/z-bon` — so a test sees exactly what production writes. The same
 * business rows as the H2 fixture, in the same order; the Geldtransit-target setting goes through the configuration
 * repository instead of a raw upsert. Only what the fiscal goldens use: `leaveTableOpen`, `openPeriodTips`, `payOut`,
 * `reverse`, `reverseSettlement` and `createBook` are still to come with the slices that move their callers.
 *
 * Seeds an `admin` (closes the day and pays out), a `cashier` (no `CASHBOOK_WRITE`) and one waiter per [Sale.waiter]
 * key, a 19 % product at 20.00, a cash and a card tender and a fiscal registered terminal on [deviceId], plus a shop of
 * its own (as the H2 fixture did; a caller that reads shop 1 only deletes it again). Needs [BootDefaults] first and
 * Koin running for [seed]/[sell] (they bill through the app's [BillService]).
 */
class SeededTippedDay(
    private val seed: TestSeed,
    private val deviceId: String,
    private val prefix: String,
) {
    /** One bill: a 20.00 item closed by [waiter] with [tip], paid entirely by cash or entirely by card. */
    data class Sale(
        val waiter: String,
        val tip: String,
        val byCard: Boolean = false,
    )

    /** waiter key -> employee UUID. */
    val waiters = mutableMapOf<String, UUID>()
    var cardPaymentTypeId: Long = 0L
        private set

    private lateinit var vat19: String
    private var cashId = 0L
    private var productId = 0L
    private var tables = 0

    fun seed(sales: List<Sale>) {
        seed.shop()
        seed.admin(employeeNumber = "${prefix}_ADM", username = "admin")
        seed.cashier(employeeNumber = "${prefix}_CSH", username = "cashier")
        sales.map { it.waiter }.distinct().forEachIndexed { i, key ->
            waiters[key] = seed.manager(employeeNumber = "${prefix}_W$i", username = "${prefix.lowercase()}_$key").id
        }
        vat19 = seed.defaultVatRates().first()
        cashId = seed.paymentType("Cash_$prefix", isCash = true).id
        cardPaymentTypeId = seed.paymentType("Card_$prefix", isCash = false).id
        val category = seed.category("$prefix Cat")
        productId = seed.product(category.id, "$prefix Product", "${prefix}_P", "20.0000").id
        tables = 0
        fiscalTerminal(seed, deviceId, "TERM-$prefix")
        sales.forEach(::sell)
    }

    /** One more [sale] on the seeded day, through [BillService]: a fresh table and session, one 20.00 item, the bill, then the session completed and the table freed. */
    fun sell(sale: Sale) {
        val waiterId = waiters.getValue(sale.waiter)
        val session = seed.tableWithSession("${prefix}T${tables++}", owner = waiterId)
        val itemId = seed.orderItem(session.sessionId, productId, "20.00", vat19)
        val paid =
            java.math
                .BigDecimal("20.00")
                .add(java.math.BigDecimal(sale.tip))
                .toPlainString()
        runBlocking {
            GlobalContext.get().get<BillService>().createBill(
                employeeId = waiterId.toString(),
                deviceId = deviceId,
                request =
                    BillDto.CreateBillRequestDto(
                        tableSessionId = session.sessionId,
                        orderItems = listOf(itemId),
                        billAmount = "20.00",
                        tips = sale.tip,
                        payments = listOf(PaymentDto.PaymentRequest(amount = paid, paymentTypeId = if (sale.byCard) cardPaymentTypeId else cashId)),
                    ),
            )
        }
        seed.completeAndFree(session)
    }

    /** Closes the day as `admin` and returns the created closing. */
    suspend fun close(client: HttpClient): ZBonDto.ZBonResponseDto {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
        val response = client.post("/api/z-bon") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Created, response.status, "closing failed: ${response.bodyAsText()}")
        return testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), response.bodyAsText())
    }

    /** `POST /api/z-bon` with [request] as [username]: the closing dialog's call, payouts included. */
    suspend fun closeWith(
        client: HttpClient,
        request: ZBonDto.CreateZBonRequestDto,
        username: String = "admin",
    ): HttpResponse {
        val token = TestAuthHelper.loginAs(client, username, deviceId = deviceId)
        return client.post("/api/z-bon") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

    /** A non-fiscal Tresor of shop [shopId] configured as the daily Geldtransit target. Returns its id. */
    fun routeTakingsToSafe(shopId: Long = 1L): Long {
        val tresor = seed.cashBook(shopId, "Tresor", isFiscal = false, datevAccount = "1010")
        seed.setting(shopId, ConfigKey.CASH_BOOK_TRANSFER_TARGET, JsonPrimitive(tresor.id.toString()), "test")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
        return tresor.id
    }

    /** Undoes [routeTakingsToSafe] so the process-wide config cache does not leak into the next test. */
    fun stopRoutingToSafe(shopId: Long = 1L) {
        seed.deleteSetting(shopId, ConfigKey.CASH_BOOK_TRANSFER_TARGET)
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /**
     * Funds cash book [cashBookId] (null = the fiscal Ladenkasse) of shop [shopId] with [amount], booked by the
     * terminal-device employee: the first employee a booted install holds, which is the one `TestData.fundCashBook`'s
     * `Employee.all().first()` found.
     */
    fun fund(
        cashBookId: Long?,
        amount: String,
        shopId: Long = 1L,
    ) = seed.fundCashBook(shopId, seed.employeeByUsername(TerminalEmployee.USERNAME).id, amount, cashBookId)

    companion object {
        /**
         * `TestData.createFiscalRegisteredTerminal`: a paired, active, fiscal, TSE-registered CASHIER terminal for
         * [deviceId] with client id [clientId] (no repository writes a chosen client id, so the row builder does).
         * Idempotent per device id.
         */
        fun fiscalTerminal(
            seed: TestSeed,
            deviceId: String,
            clientId: String,
            role: String = "CASHIER",
        ) {
            val existing = seed.read { seed.repository<org.example.project.features.terminal.domain.repository.TerminalRepository>().findByDeviceId(deviceId) }
            if (existing != null) return
            val now =
                org.example.project.utils.formatter
                    .currentTimeStamp()
            seed.rows.insert(
                "terminals",
                "device_id" to deviceId,
                "terminal_id" to clientId,
                "role" to role,
                "fiscal" to true,
                "tse_client_registered" to true,
                "is_active" to true,
                "registered_at" to now,
                "last_seen_at" to now,
            )
        }
    }
}
