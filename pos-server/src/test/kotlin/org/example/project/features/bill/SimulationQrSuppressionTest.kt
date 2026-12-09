package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.sales.TseTransactionRow
import org.example.project.testutils.seed.sales.billResponse
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.tseTransactionRow
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * B2: in SIMULATION mode the TSE driver returns a fabricated signature —
 * `base64("SIM-<millis>-<tx>-<hash>")` — and the literal public key `base64("SIMULATED_PUBLIC_KEY")`
 * (`pos-tse/.../BaseTseSignOperation.kt` generateSimulatedSignResult).
 *
 * `BillMapper` built `tseQrCodeContent` whenever a transaction existed, with no mode guard, so
 * those fabricated values were printed on the customer's Beleg. Anhang I p. 122 makes the QR a
 * SUBSTITUTE for the readable §6 KassenSichV data, so a simulated QR asserts TSE protection that
 * does not exist — and directly contradicts the DSFinV-K export, which suppresses simulated
 * transactions and reports the same Vorgang as `TSE_TA_FEHLER = "TSE-Simulationsmodus"`.
 *
 * A Kassennachschau scanning that QR gets a failed Beleg-Verifikation and then finds the export
 * saying the Beleg was never secured. Emitting no QR is correct: an incomplete receipt is a
 * defect, a receipt carrying a fake signature is a false fiscal statement.
 *
 * On TestDb (step 5 S4e): the attached TSE transaction is a row of the row builder, the response the record read.
 */
@Tag("testdb")
@DisplayName("Receipt QR suppression in SIMULATION mode (B2)")
class SimulationQrSuppressionTest {
    private val deviceId = "sim-qr-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `a SIMULATION-signed bill exposes no QR content`() =
        testDbApp(
            setupData = { db ->
                val qr = db.seed.billQrContentForMode(TseMode.SIMULATION, "SIMQR")
                assertNull(
                    qr,
                    "a fabricated SIM-… signature must never reach the printed Beleg — the export " +
                        "reports the same Vorgang as TSE_TA_FEHLER \"TSE-Simulationsmodus\"",
                )
            },
        ) { _, _ -> }

    @Test
    fun `a NORMAL-signed bill still exposes QR content`() =
        testDbApp(
            setupData = { db ->
                val qr = db.seed.billQrContentForMode(TseMode.NORMAL, "REALQR")
                assertNotNull(
                    qr,
                    "the guard must suppress ONLY simulated signatures; a real one still has to be " +
                        "printable, otherwise every receipt loses its §6 KassenSichV data",
                )
            },
        ) { _, _ -> }

    /**
     * Bills a one-item session through the real service, then attaches a fully-populated TSE transaction in [mode]
     * (every field [org.example.project.features.bill.mapper.toQrCodeDataDto] requires must be non-null, or it
     * returns null for reasons unrelated to the mode guard). Returns the `tseQrCodeContent` the client would print.
     */
    private fun TestSeed.billQrContentForMode(
        mode: TseMode,
        suffix: String,
    ): String? {
        val admin = admin(employeeNumber = "SQ_$suffix", username = "sq_$suffix")
        val vats = defaultVatRates()
        val cash = paymentType("Cash_$suffix", isCash = true)
        val tws = tableWithSession("T_$suffix", owner = admin.id) // tableNumber is varchar(10)
        val category = category("SimQr Cat $suffix")
        val product = product(category.id, "SimQr Product $suffix", "SQ_$suffix", "10.0000")
        terminal(deviceId + suffix, "TERM-$suffix")
        val itemId = orderLine(tws.sessionId, product.id, vats.first(), "10.00")

        val billService = GlobalContext.get().get<BillService>()
        val response =
            runBlocking {
                billService.createBill(
                    employeeId = admin.id.toString(),
                    deviceId = deviceId + suffix,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = tws.sessionId,
                            orderItems = listOf(itemId),
                            billAmount = "10.00",
                            payments =
                                listOf(
                                    PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash.id),
                                ),
                        ),
                )
            }

        val signature =
            tseTransactionRow(
                TseTransactionRow(
                    serial = "SN-$suffix",
                    number = 77L,
                    processType = "Kassenbeleg-V1",
                    mode = mode,
                    processDataHash = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
                    signature = "c2lnbmF0dXJl",
                    signatureCounter = 4131L,
                    signatureAlgorithm = "ecdsa-plain-SHA384",
                    publicKey = "cHVibGlj",
                    clientId = "TERM-$suffix",
                    startTime = currentTimeStamp(),
                    endTime = currentTimeStamp(),
                    tseStartTimestamp = 1_574_422_188L,
                    tseTimestamp = 1_574_422_189L,
                ),
            )
        rows.update("bill", mapOf("tse_transaction_id" to signature), mapOf("id" to response.billId))
        return billResponse(response.billId).tseQrCodeContent
    }
}
