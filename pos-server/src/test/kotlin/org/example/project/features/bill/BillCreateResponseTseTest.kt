package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.data.service.BillServiceImpl
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.tse.data.service.TseSaleSigningGateway
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * E2E round 4, R4-2: `POST /api/v1/bills` answered with the DTO built *before* signing, so an
 * online-signed sale came back with `tseTransactionId: null` while the database held the
 * transaction — and the till renders its receipt dialog, QR code included, from that reply.
 *
 * The harness signs for real: SIMULATION mode through the production [TseVorgangSigner], with only
 * the device replaced. The default test app never signs a bill (its TSE is DISABLED), which would
 * leave the reply's null indistinguishable from a bill with no signature at all.
 */
@Tag("testdb")
@DisplayName("createBill — the reply carries the signature the bill was given")
class BillCreateResponseTseTest {
    private val deviceId = "resp-tse-device"

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    /** A device that quick-signs, which is all SIMULATION asks of it. */
    private val simulatingDevice: TseSignProvider =
        Proxy.newProxyInstance(
            TseSignProvider::class.java.classLoader,
            arrayOf(TseSignProvider::class.java),
        ) { _, method, args ->
            when (method.name) {
                "quickSign" ->
                    TseDto.SignResultDto(
                        success = true,
                        processType = args!![0] as String,
                        transactionNumber = 41L,
                        signature = "U0lH",
                        timestamp = 1_790_000_000L,
                        serialNumber = "AA".repeat(32),
                        signatureCounter = 82L,
                        signatureAlgorithm = "ecdsa-plain-SHA384",
                        startTimestamp = 1_790_000_000L,
                    )
                "checkHealth" ->
                    TseDto.HealthCheckResultDto(
                        healthy = true,
                        initialized = true,
                        validTime = true,
                        passedSelfTest = true,
                        remainingSignatures = 1_000L,
                        availableCapacity = 1_000L,
                    )
                "isConnected" -> true
                "getCachedMode" -> "SIMULATION"
                "toString" -> "SimulatingDevice"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("TseSignProvider.${method.name} is not used here")
            }
        } as TseSignProvider

    private fun billService(): BillServiceImpl {
        val koin = GlobalContext.get()
        return BillServiceRig.billService(
            mapOf(
                SaleSigningGateway::class.java to
                    TseSaleSigningGateway(
                        tseServiceFactory =
                            TseServiceFactory(
                                simulatingDevice,
                                TseVorgangSigner(simulatingDevice, koin.get(), koin.get(), koin.get(), koin.get()),
                            ),
                        tseSigningQueueService = koin.get(),
                        configManager = ShopConfigurationManager,
                        lateSigningRepository = koin.get(),
                        transactionAudit = koin.get(),
                    ),
            ),
        )
    }

    @Test
    fun `the reply names the TSE transaction stored on the bill`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val seed = db.seed
            val admin = seed.admin(employeeNumber = "RESP_A", username = "resp_a")
            val cash = seed.paymentType("Bar_RESP", isCash = true)
            val vat19 = seed.defaultVatRates().first()
            val tws = seed.tableWithSession("RESP_1", owner = admin.id)
            val category = seed.category("RESP Cat")
            val product = seed.product(category.id, "RESP Product", "RESP_1", "12.0000")
            seed.terminal(deviceId, "RESP-CLIENT")
            val itemId = seed.orderLine(tws.sessionId, product.id, vat19, "12.00")
            runBlocking {
                ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420"))
            }

            try {
                val reply =
                    runBlocking {
                        billService().createBill(
                            employeeId = admin.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(itemId),
                                    billAmount = "12.00",
                                    tips = "0.00",
                                    payments = listOf(PaymentDto.PaymentRequest("12.00", cash.id)),
                                ),
                        )
                    }

                val stored =
                    db.sql
                        .rows("SELECT tse_transaction_id FROM bill WHERE id = ?", reply.billId)
                        .single()
                        .longOrNull("tse_transaction_id")
                assertNotNull(stored, "the harness must sign the bill, or this proves nothing")
                assertEquals(stored, reply.tseTransactionId, "the reply must carry the transaction the bill was signed with")
            } finally {
                runBlocking {
                    ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420"))
                }
            }
        }
}
