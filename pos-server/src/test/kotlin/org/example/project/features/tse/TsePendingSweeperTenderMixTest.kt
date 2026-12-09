package org.example.project.features.tse

import io.ktor.client.HttpClient
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningKind
import org.example.project.features.order.RecordingSaleSigning
import org.example.project.features.tse.data.service.TseDeviceInfoCache
import org.example.project.features.tse.data.service.TseSaleSigningGateway
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.testutils.seed.SeededBillSales
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.fiscal.tseTransactions
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentInstant
import org.example.project.utils.formatter.getTimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

/**
 * Follow-up 6(g): the pending sweeper was exercised only with a single-tender cash sale. Here a sale with a tip, a
 * voucher redemption, a card tender and a foreign-currency (CHF) sale with two tenders are closed through the real
 * route, whose live signing payload a [RecordingSaleSigning] records. Each bill is then stranded the way a crash between
 * the sale's commit and its signing leaves it (PENDING, unsigned, no queue row, past the grace period); the sweeper must
 * queue it with exactly the processData the live path handed the signer, and the queue worker must sign exactly that.
 *
 * On TestDb (step 5 S4d): the sales are `SeededBillSales` (the `BillPayloadScenarios` sales on `TestSeed`) inside the
 * same app setup `BillPayloadScenarios.app` builds (TSE DISABLED, 19/7/0 % rates, a fiscal till, the recording signer).
 */
@Tag("testdb")
@DisplayName("TsePendingSweeper — tips, vouchers and non-cash tenders are re-signed with the live sale's processData")
@OptIn(ExperimentalTime::class)
class TsePendingSweeperTenderMixTest {
    @BeforeEach
    fun forgetDevice() = TseDeviceInfoCache.forgetSerialForTests()

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    @Test
    fun `a sale with a tip is re-signed with the live processData`() =
        app { client, db, sales ->
            val payload = sweepAndResign(client, db) { sales.employeeTipSale(it) }
            // The EMPLOYEE tip is not taxable: it rides in the fifth (non-taxable) slot of the receipt.
            assertEquals("1.50", vatSlots(payload)[4], payload)
        }

    @Test
    fun `a sale paid partly by a voucher redemption is re-signed with the live processData`() =
        app { client, db, sales -> sweepAndResign(client, db) { sales.voucherSale(it) } }

    @Test
    fun `a card sale is re-signed with the live processData`() =
        app { client, db, sales ->
            val payload = sweepAndResign(client, db) { sales.cardSale(it) }
            assertTrue(payload.contains(":Unbar"), payload)
        }

    @Test
    fun `a foreign-currency sale with a cash and a card tender is re-signed with the live processData`() =
        app { client, db, sales ->
            try {
                val payload = sweepAndResign(client, db) { sales.mixedSale(it) }
                assertTrue(payload.contains("CHF"), payload)
            } finally {
                sales.resetCurrency()
            }
        }

    /** `BillPayloadScenarios.app` on TestDb. */
    private fun app(block: suspend (HttpClient, TestDbScope, SeededBillSales) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.seed.setTseMode(TseMode.DISABLED)
                db.seed.defaultVatRates()
                db.seed.vat("C", "Zero", "0.0000")
                SeededTippedDay.fiscalTerminal(db.seed, DEVICE_ID, CLIENT_ID)
            },
            overrides =
                listOf(
                    module {
                        single<SaleSigningGateway> { RecordingSaleSigning(TseSaleSigningGateway(get(), get(), get(), get(), get())) }
                    },
                ),
        ) { client, db -> block(client, db, SeededBillSales(db.seed, DEVICE_ID)) }

    /** Every `processData` handed to the signer so far, in order; each one a RECEIPT for a BILL from [CLIENT_ID]. */
    private fun signedProcessData(): List<String> =
        (GlobalContext.get().get<SaleSigningGateway>() as RecordingSaleSigning).requests.map { request ->
            assertEquals(SaleSigningKind.RECEIPT, request.kind)
            assertEquals(TseEntityType.BILL, request.entityType)
            assertEquals(CLIENT_ID, request.clientId)
            request.processData
        }

    /**
     * Closes the sale [sell] makes, strands it, sweeps, and processes the queue row with a scripted TSE. Asserts the
     * queue row and the signed transaction both carry the live payload, and returns that payload.
     */
    private suspend fun sweepAndResign(
        client: HttpClient,
        db: TestDbScope,
        sell: suspend (HttpClient) -> SeededBillSales.Sale,
    ): String {
        val billId = sell(client).billId
        val live = signedProcessData().single()
        strand(db, billId)
        val device = ScriptedTseSignProvider()
        val queue = db.fiscal.queueService(device, db.fiscal.auditService())

        assertEquals(1, db.fiscal.pendingSweeper(queue).sweep(), "the stranded bill is queued")

        val entry = assertNotNull(db.seed.read { db.fiscal.queueRepository().findByReference(billId.toString(), TseEntityType.BILL) })
        assertEquals(live, entry.processData, "the sweeper rebuilds the processData the live sale signed, byte for byte")
        queue.processEntry(entry.id)
        assertEquals(listOf("start", "finish:100:Kassenbeleg-V1"), device.calls)
        val signed = db.tseTransactions().single { it.referenceId == billId.toString() }.let { it.state to it.processDataHash }
        assertEquals(TseTransactionState.FINISHED to live, signed, "the Nachsignierung signs the live processData")
        return live
    }

    /** What a crash between the sale's commit and its signing leaves: PENDING, unsigned, aged past the grace period. */
    private fun strand(
        db: TestDbScope,
        billId: Long,
    ) = db.seed.rows.update(
        "bill",
        set =
            mapOf(
                "tse_signing_status" to TseSigningStatus.PENDING,
                "tse_transaction_id" to null,
                "end_time" to currentInstant().minus(30.minutes).toLocalDateTime(getTimeZone()),
            ),
        where = mapOf("id" to billId),
    )

    /** The five VAT slots of a Kassenbeleg-V1 payload (`Beleg^a_b_c_d_e^payments`). */
    private fun vatSlots(payload: String): List<String> = payload.split('^')[1].split('_')

    private companion object {
        const val DEVICE_ID = "bill-payload-device"
        const val CLIENT_ID = "TERM-BSC"
    }
}
