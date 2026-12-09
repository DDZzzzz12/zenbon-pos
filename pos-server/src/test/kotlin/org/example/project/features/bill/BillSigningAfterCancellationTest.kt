package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.order.RecordingSaleSigning
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.simulatedTseTransaction
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The bill's TSE signing runs after the bill committed. What the signing returned must reach the bill row whatever
 * happens to the caller meanwhile: a till request cancelled right after `SaleSigningGateway.attempt` returns still
 * links the signed TSE transaction and stamps SIGNED, and the cancellation still reaches the caller. Before, the bill
 * stayed PENDING without a transaction, which is exactly what `TsePendingSweeper` picks up and signs a second time.
 * The Storno signs through the same path and keeps its link the same way, and a rebook cancelled after its Storno
 * signed still attempts and links its Neubuchung. A FAIL-mode outcome leaves the committed bill with the attempt's status and answers 503 `TSE_SIGNING_FAILED`.
 */
@Tag("testdb")
@DisplayName("createBill, the Storno and the rebook record the signing outcome after the caller is cancelled")
class BillSigningAfterCancellationTest {
    private val deviceId = "bill-signing-after-cancel-device"

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    private class Seed(
        val employeeId: String,
        val request: BillDto.CreateBillRequestDto,
    )

    private lateinit var db: TestDbScope

    private fun TestDbScope.seedSale(): Seed {
        this@BillSigningAfterCancellationTest.db = this
        seed.setTseMode(TseMode.SIMULATION)
        val manager = seed.manager(employeeNumber = "BSAC_MGR", username = "bsac_mgr")
        val vat = seed.defaultVatRates().first()
        val cash = seed.paymentType("BSAC_Cash", isCash = true)
        seed.fiscalTerminal(deviceId, "TERM-BSAC")
        val tws = seed.tableWithSession("BSAC1", owner = manager.id)
        val category = seed.category("BSAC_Cat")
        val product = seed.product(category.id, "BSAC_Prod", "BSAC_P", "12.0000")
        val itemId = seed.orderLine(tws.sessionId, product.id, vat, "12.00")
        return Seed(
            employeeId = manager.id.toString(),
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

    private fun service(signing: SaleSigningGateway) = BillServiceRig.billService(mapOf(SaleSigningGateway::class.java to signing))

    /** The one bill's TSE link and signing status. */
    private fun billRow(
        where: String,
        vararg params: Any?,
    ): Pair<Long?, TseSigningStatus> =
        db.sql.rows("SELECT tse_transaction_id, tse_signing_status FROM bill WHERE $where", *params).single().let {
            it.longOrNull("tse_transaction_id") to TseSigningStatus.valueOf(it["tse_signing_status"] as String)
        }

    private fun bill(): Pair<Long?, TseSigningStatus> = billRow("TRUE")

    private fun reverseOf(billId: Long) = billRow("deleted_bill_id = ?", billId)

    /** `TsePendingSweeper.sweep`'s candidate predicate, without its grace period: a PENDING, unlinked forward sale. */
    private fun sweeperCandidates(): List<Long> =
        db.sql.longs("SELECT id FROM bill WHERE tse_signing_status = 'PENDING' AND tse_transaction_id IS NULL AND deleted_bill_id IS NULL ORDER BY id")

    /** A fresh simulated TSE transaction numbered [number] for [request]'s Vorgang (`TseTransactionRepository`). */
    private fun simulatedTx(
        request: SaleSigningRequest,
        number: Long,
    ) = db.seed.simulatedTseTransaction("SIM-BSAC", number, "Kassenbeleg-V1", request.referenceId, request.entityType.name)

    @Test
    fun `a caller cancelled after the signing still gets the signature linked, and sees the cancellation`() =
        testDbApp(
            setupData = { scope ->
                val seed = scope.seedSale()
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        val tx = simulatedTx(request, 51L)
                        signedId = tx.id
                        checkNotNull(caller).cancel()
                        SaleSigningAttempt(tx, TseSigningStatus.SIGNED, enqueue = false, rethrow = null, lateReason = null, lateReasonText = null)
                    }
                val service = service(signing)

                val failure =
                    runBlocking {
                        val call = async(start = CoroutineStart.LAZY) { service.createBill(seed.employeeId, deviceId, seed.request) }
                        caller = call
                        call.start()
                        runCatching { call.await() }.exceptionOrNull()
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                val stored = bill()
                assertEquals(signedId, stored.first, "the signed TSE transaction is linked")
                assertEquals(TseSigningStatus.SIGNED, stored.second)
                assertEquals(emptyList(), sweeperCandidates(), "the sweeper finds nothing to sign a second time")
            },
        ) { _, _ -> }

    @Test
    fun `a Storno cancelled after signing keeps its link`() =
        testDbApp(
            setupData = { scope ->
                val seed = scope.seedSale()
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        // The sale is left unsigned; the Storno, the second signing, cancels its caller once signed.
                        val stornoCaller = caller ?: return@RecordingSaleSigning RecordingSaleSigning.UNSIGNED
                        val tx = simulatedTx(request, 52L)
                        signedId = tx.id
                        stornoCaller.cancel()
                        SaleSigningAttempt(tx, TseSigningStatus.SIGNED, enqueue = false, rethrow = null, lateReason = null, lateReasonText = null)
                    }
                val service = service(signing)
                val sale = runBlocking { service.createBill(seed.employeeId, deviceId, seed.request) }

                val failure =
                    runBlocking {
                        val call =
                            async(start = CoroutineStart.LAZY) {
                                service.deleteBill(seed.employeeId, deviceId, sale.billId.toString(), "BSAC storno", restoreSession = false)
                            }
                        caller = call
                        call.start()
                        runCatching { call.await() }.exceptionOrNull()
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(2, signing.requests.size, "the sale and the Storno were each signed once")
                val reverse = reverseOf(sale.billId)
                assertEquals(signedId, reverse.first, "the Storno's signed TSE transaction is linked")
                assertEquals(TseSigningStatus.SIGNED, reverse.second)
            },
        ) { _, _ -> }

    /** A SIGNED attempt for [request] with a fresh simulated TSE transaction numbered [number]. */
    private fun signedAttempt(
        request: SaleSigningRequest,
        number: Long,
    ): SaleSigningAttempt {
        val tx = simulatedTx(request, number)
        return SaleSigningAttempt(tx, TseSigningStatus.SIGNED, enqueue = false, rethrow = null, lateReason = null, lateReasonText = null)
    }

    /** A FAIL-mode outcome: nothing signed, status FAILED, the gateway's 503 to rethrow. */
    private val failModeAttempt =
        SaleSigningAttempt(
            transaction = null,
            status = TseSigningStatus.FAILED,
            enqueue = false,
            rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
            lateReason = null,
            lateReasonText = null,
        )

    /** Starts [block] lazily, hands its job to [bind] before it runs, and returns what it threw. */
    private fun cancellableCall(
        bind: (Job) -> Unit,
        block: suspend () -> Unit,
    ): Throwable? =
        runBlocking {
            val call = async(start = CoroutineStart.LAZY) { block() }
            bind(call)
            call.start()
            runCatching { call.await() }.exceptionOrNull()
        }

    /**
     * Rebooks a sale to card while the caller is cancelled inside the Storno's attempt: [beforeStornoSigned] cancels
     * as the attempt starts, before the TSE did anything; otherwise once it signed. Every attempt suspends first, as a
     * real TSE call does (it runs on the TSE thread), so a cancelled caller is seen there. Both Belege must be signed
     * and linked, the Storno's link recorded before the Neubuchung's attempt, and the caller must see the cancellation.
     */
    private fun TestDbScope.rebookCancelledInTheStornosAttempt(beforeStornoSigned: Boolean) {
        val seed = seedSale()
        val card = this.seed.paymentType("BSAC_Card", isCash = false)
        var caller: Job? = null
        var saleId = 0L
        val signedIds = mutableMapOf<String, Long>()
        var stornoLinkedBeforeNeubuchung: Boolean? = null
        val signing =
            RecordingSaleSigning(GlobalContext.get().get()) { request ->
                // The sale is left unsigned; the rebook signs its Storno, then its Neubuchung.
                val rebookCaller = caller ?: return@RecordingSaleSigning RecordingSaleSigning.UNSIGNED
                val isStorno = signedIds.isEmpty()
                if (isStorno && beforeStornoSigned) rebookCaller.cancel()
                yield()
                if (!isStorno) {
                    stornoLinkedBeforeNeubuchung = reverseOf(saleId).first == signedIds.getValue("storno")
                }
                val attempt = signedAttempt(request, if (isStorno) 53L else 54L)
                signedIds[if (isStorno) "storno" else "neubuchung"] = checkNotNull(attempt.transaction).id
                if (isStorno && !beforeStornoSigned) rebookCaller.cancel()
                attempt
            }
        val service = service(signing)
        saleId = runBlocking { service.createBill(seed.employeeId, deviceId, seed.request) }.billId

        val failure =
            cancellableCall({ caller = it }) {
                service.rebookBill(
                    seed.employeeId,
                    deviceId,
                    saleId.toString(),
                    BillDto.RebookRequestDto(payments = listOf(PaymentDto.PaymentRequest("12.00", card.id))),
                    actorCapabilities = emptySet(),
                )
            }

        assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
        assertEquals(3, signing.requests.size, "the sale, the Storno and the Neubuchung were each attempted once")
        assertEquals(true, stornoLinkedBeforeNeubuchung, "the Storno's link is recorded before the Neubuchung's attempt")
        val storno = reverseOf(saleId)
        assertEquals(signedIds["storno"], storno.first, "the Storno's signed TSE transaction is linked")
        assertEquals(TseSigningStatus.SIGNED, storno.second)
        val neubuchung = billRow("rebooks_bill_id = ?", saleId)
        assertEquals(signedIds["neubuchung"], neubuchung.first, "the Neubuchung's signed TSE transaction is linked")
        assertEquals(TseSigningStatus.SIGNED, neubuchung.second)
    }

    @Test
    fun `a rebook cancelled after the Storno signed still attempts and links the Neubuchung`() =
        testDbApp(setupData = { it.rebookCancelledInTheStornosAttempt(beforeStornoSigned = false) }) { _, _ -> }

    @Test
    fun `a rebook cancelled as the Storno's attempt starts still signs and links both Belege`() =
        testDbApp(setupData = { it.rebookCancelledInTheStornosAttempt(beforeStornoSigned = true) }) { _, _ -> }

    @Test
    fun `a Storno cancelled as its attempt starts is still signed and linked`() =
        testDbApp(
            setupData = { scope ->
                val seed = scope.seedSale()
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        // The sale is left unsigned; the Storno's caller is cancelled before the TSE did anything.
                        val stornoCaller = caller ?: return@RecordingSaleSigning RecordingSaleSigning.UNSIGNED
                        stornoCaller.cancel()
                        yield()
                        signedAttempt(request, 55L).also { signedId = checkNotNull(it.transaction).id }
                    }
                val service = service(signing)
                val sale = runBlocking { service.createBill(seed.employeeId, deviceId, seed.request) }

                val failure =
                    cancellableCall({ caller = it }) {
                        service.deleteBill(seed.employeeId, deviceId, sale.billId.toString(), "BSAC storno", restoreSession = false)
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(2, signing.requests.size, "the sale and the Storno were each attempted once")
                val reverse = reverseOf(sale.billId)
                assertEquals(signedId, reverse.first, "the Storno's signed TSE transaction is linked")
                assertEquals(TseSigningStatus.SIGNED, reverse.second)
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode Storno whose caller is cancelled surfaces the cancellation with the 503 suppressed`() =
        testDbApp(
            setupData = { scope ->
                val seed = scope.seedSale()
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        val stornoCaller = caller ?: return@RecordingSaleSigning RecordingSaleSigning.UNSIGNED
                        stornoCaller.cancel()
                        yield()
                        failModeAttempt
                    }
                val service = service(signing)
                val sale = runBlocking { service.createBill(seed.employeeId, deviceId, seed.request) }

                val failure =
                    cancellableCall({ caller = it }) {
                        service.deleteBill(seed.employeeId, deviceId, sale.billId.toString(), "BSAC storno", restoreSession = false)
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                // The caller may see kotlinx's stack-trace-recovered copy of the cancellation, whose cause is the original.
                val chain = generateSequence<Throwable>(failure) { it.cause }.toList()
                val suppressed = chain.flatMap { it.suppressed.toList() }.filterIsInstance<PosException>().singleOrNull()
                val seen = chain.map { it to it.suppressed.toList() }
                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, suppressed?.code, "the FAIL-mode error rides along: $seen")
                assertEquals(TseSigningStatus.FAILED, reverseOf(sale.billId).second, "the committed Storno keeps the attempt's status")
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode outcome leaves the committed bill with the attempt's status and answers 503`() =
        testDbApp(
            setupData = { scope ->
                val seed = scope.seedSale()
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        SaleSigningAttempt(
                            transaction = null,
                            status = TseSigningStatus.FAILED,
                            enqueue = false,
                            rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
                            lateReason = null,
                            lateReasonText = null,
                        )
                    }

                val error = assertFailsWith<PosException> { runBlocking { service(signing).createBill(seed.employeeId, deviceId, seed.request) } }

                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, error.code)
                assertEquals(HttpStatusCode.ServiceUnavailable, error.httpStatus)
                val stored = bill()
                assertEquals(TseSigningStatus.FAILED, stored.second, "the committed bill keeps the attempt's status")
                assertEquals(null, stored.first, "no transaction was linked")
            },
        ) { _, _ -> }
}
