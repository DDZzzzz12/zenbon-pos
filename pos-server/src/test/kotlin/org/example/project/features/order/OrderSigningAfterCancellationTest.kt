package org.example.project.features.order

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.order.domain.service.OrderService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.simulatedTseTransaction
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The order's TSE signing runs after the order committed. What the signing returned must reach the order row
 * whatever happens to the caller meanwhile: a till request cancelled right after `SaleSigningGateway.attempt`
 * returns still links the signed TSE transaction and stamps SIGNED, and the cancellation still reaches the
 * caller. The attempt itself runs to completion too: a caller cancelled as the TSE call starts still gets the order
 * signed and linked, or queued for Nachsignierung (no sweeper re-drives an order). A FAIL-mode outcome leaves the
 * committed order CANCELLED and answers 503 `TSE_SIGNING_FAILED`; when the caller is cancelled meanwhile, the order
 * is CANCELLED all the same and the caller sees its cancellation with the 503 attached as suppressed.
 */
@Tag("testdb")
@DisplayName("createOrder records the signing outcome after the caller is cancelled")
class OrderSigningAfterCancellationTest {
    private val deviceId = "signing-after-cancel-device"

    private class Seed(
        val employeeId: String,
        val sessionId: Long,
        val tableId: Long,
        val productId: Long,
    )

    private fun TestSeed.seed(): Seed {
        setTseMode(TseMode.SIMULATION)
        val manager = manager(employeeNumber = "SAC_MGR", username = "sac_mgr")
        defaultVatRates()
        fiscalTerminal(deviceId, "TERM-SAC")
        val tws = tableWithSession("SAC1")
        val category = category("SAC_Cat")
        val product = product(category.id, "SAC_Prod", "SAC_P", "5.0000")
        return Seed(manager.id.toString(), tws.sessionId, tws.tableId, product.id)
    }

    private fun request(seed: Seed) =
        OrderDto.CreateOrderRequestDto(
            tableInfoId = seed.sessionId,
            tableId = seed.tableId,
            orderItems = listOf(OrderItemDto.CreateOrderItemRequestDto(productId = seed.productId, unitPrice = "5.00")),
        )

    /** The one order's TSE link, signing status and order status. */
    private data class StoredOrder(
        val tseTransactionId: Long?,
        val tseSigningStatus: TseSigningStatus,
        val orderStatus: OrderStatus,
    )

    private fun TestDbScope.order(): StoredOrder =
        sql.rows("SELECT tse_transaction_id, tse_signing_status, order_status FROM t_order").single().let {
            StoredOrder(
                it.longOrNull("tse_transaction_id"),
                TseSigningStatus.valueOf(it["tse_signing_status"] as String),
                OrderStatus.valueOf(it["order_status"] as String),
            )
        }

    /** Every Nachsignierung queue entry, as (reference id, entity type). */
    private fun TestDbScope.queueEntries(): List<Pair<String, TseEntityType>> =
        sql.rows("SELECT reference_id, entity_type FROM tse_signing_queue ORDER BY id").map {
            it["reference_id"] as String to TseEntityType.valueOf(it["entity_type"] as String)
        }

    /** A SIGNED attempt with a fresh simulated TSE transaction numbered [number]. */
    private fun TestDbScope.signedAttempt(
        request: SaleSigningRequest,
        number: Long,
    ): SaleSigningAttempt {
        val tx = seed.simulatedTseTransaction("SIM-SAC", number, "Bestellung-V1", request.referenceId, request.entityType.name)
        return SaleSigningAttempt(tx, TseSigningStatus.SIGNED, enqueue = false, rethrow = null, lateReason = null, lateReasonText = null)
    }

    /** A QUEUE-mode outcome: nothing signed, status QUEUED, to be handed to the Nachsignierung queue. */
    private val queuedAttempt =
        SaleSigningAttempt(
            transaction = null,
            status = TseSigningStatus.QUEUED,
            enqueue = true,
            rethrow = null,
            lateReason = TseLateSigningReason.TSE_UNAVAILABLE,
            lateReasonText = "device unreachable",
        )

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

    /** Starts [block] lazily under a supervisor, hands its job to [bind] before it runs, and returns what it threw. */
    private fun cancellableCall(
        bind: (Job) -> Unit,
        block: suspend () -> Unit,
    ): Throwable? =
        runBlocking {
            supervisorScope {
                val call = async(start = CoroutineStart.LAZY) { block() }
                bind(call)
                call.start()
                runCatching { call.await() }.exceptionOrNull()
            }
        }

    /** The TSE_SIGNING_FAILED rejection attached as suppressed anywhere on [failure]'s cause chain, or null. */
    private fun suppressedRejection(failure: Throwable?): PosException? =
        generateSequence(failure) { it.cause }
            .flatMap { it.suppressed.asSequence() }
            .filterIsInstance<PosException>()
            .singleOrNull { it.code == PosErrorCode.TSE_SIGNING_FAILED }

    @Test
    fun `a caller cancelled after the signing still gets the signature linked, and sees the cancellation`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        val attempt = db.signedAttempt(request, 41L)
                        signedId = checkNotNull(attempt.transaction).id
                        checkNotNull(caller).cancel()
                        attempt
                    }
                val service: OrderService = OrderServiceRig.orderService(signing = signing)

                val failure =
                    runBlocking {
                        val call =
                            async(start = CoroutineStart.LAZY) {
                                service.createOrder(request(seed), seed.employeeId, deviceId, actorCapabilities = emptySet())
                            }
                        caller = call
                        call.start()
                        runCatching { call.await() }.exceptionOrNull()
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                val stored = db.order()
                assertEquals(signedId, stored.tseTransactionId, "the signed TSE transaction is linked")
                assertEquals(TseSigningStatus.SIGNED, stored.tseSigningStatus)
                assertEquals(OrderStatus.CONFIRMED, stored.orderStatus)
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode outcome cancels the committed order and answers 503`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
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
                val service: OrderService = OrderServiceRig.orderService(signing = signing)

                val error =
                    assertFailsWith<PosException> {
                        runBlocking { service.createOrder(request(seed), seed.employeeId, deviceId, actorCapabilities = emptySet()) }
                    }

                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, error.code)
                assertEquals(HttpStatusCode.ServiceUnavailable, error.httpStatus)
                val stored = db.order()
                assertEquals(OrderStatus.CANCELLED, stored.orderStatus)
                assertEquals(TseSigningStatus.FAILED, stored.tseSigningStatus)
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode outcome still cancels the order when the caller is cancelled after the signing`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        checkNotNull(caller).cancel()
                        SaleSigningAttempt(
                            transaction = null,
                            status = TseSigningStatus.FAILED,
                            enqueue = false,
                            rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
                            lateReason = null,
                            lateReasonText = null,
                        )
                    }
                val service: OrderService = OrderServiceRig.orderService(signing = signing)

                // A supervisor scope, so the call's failure stays the call's and does not fail runBlocking itself.
                val failure =
                    runBlocking {
                        supervisorScope {
                            val call =
                                async(start = CoroutineStart.LAZY) {
                                    service.createOrder(request(seed), seed.employeeId, deviceId, actorCapabilities = emptySet())
                                }
                            caller = call
                            call.start()
                            runCatching { call.await() }.exceptionOrNull()
                        }
                    }

                // The caller's cancellation is rethrown once the order is CANCELLED, with the 503 riding along.
                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, suppressedRejection(failure)?.code, "the FAIL-mode rejection rides along")
                val stored = db.order()
                assertEquals(OrderStatus.CANCELLED, stored.orderStatus, "the committed order is cancelled all the same")
                assertEquals(TseSigningStatus.FAILED, stored.tseSigningStatus)
            },
        ) { _, _ -> }

    @Test
    fun `a caller cancelled as the attempt starts still gets the order signed and linked`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        // Cancelled before the TSE did anything; the attempt suspends, as a real TSE call does.
                        checkNotNull(caller).cancel()
                        yield()
                        db.signedAttempt(request, 43L).also { signedId = checkNotNull(it.transaction).id }
                    }
                val service: OrderService = OrderServiceRig.orderService(signing = signing)

                val failure =
                    cancellableCall({ caller = it }) {
                        service.createOrder(request(seed), seed.employeeId, deviceId, actorCapabilities = emptySet())
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(1, signing.requests.size, "the order was attempted once")
                val stored = db.order()
                assertEquals(signedId, stored.tseTransactionId, "the signed TSE transaction is linked")
                assertEquals(TseSigningStatus.SIGNED, stored.tseSigningStatus)
                assertEquals(OrderStatus.CONFIRMED, stored.orderStatus)
            },
        ) { _, _ -> }

    @Test
    fun `a caller cancelled as a queued attempt starts still gets the order queued`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        checkNotNull(caller).cancel()
                        yield()
                        queuedAttempt
                    }
                val service: OrderService = OrderServiceRig.orderService(signing = signing)

                val failure =
                    cancellableCall({ caller = it }) {
                        service.createOrder(request(seed), seed.employeeId, deviceId, actorCapabilities = emptySet())
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                val stored = db.order()
                // The queue marks the queued Vorgang PENDING itself; what tells it apart from a stranded one is the entry.
                assertEquals(TseSigningStatus.PENDING, stored.tseSigningStatus, "the queue marked the order PENDING")
                assertEquals(
                    listOf(signing.requests.single().referenceId to TseEntityType.ORDER),
                    db.queueEntries(),
                    "the order has its one Nachsignierung queue entry",
                )
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode outcome still cancels the order when the caller is cancelled as the attempt starts`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        checkNotNull(caller).cancel()
                        yield()
                        failModeAttempt
                    }
                val service: OrderService = OrderServiceRig.orderService(signing = signing)

                val failure =
                    cancellableCall({ caller = it }) {
                        service.createOrder(request(seed), seed.employeeId, deviceId, actorCapabilities = emptySet())
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, suppressedRejection(failure)?.code, "the FAIL-mode rejection rides along")
                val stored = db.order()
                assertEquals(OrderStatus.CANCELLED, stored.orderStatus, "the committed order is cancelled all the same")
                assertEquals(TseSigningStatus.FAILED, stored.tseSigningStatus)
            },
        ) { _, _ -> }
}
