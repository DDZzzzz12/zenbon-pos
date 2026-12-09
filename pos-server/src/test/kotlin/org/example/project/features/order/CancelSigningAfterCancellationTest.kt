package org.example.project.features.order

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.simulatedTseTransaction
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A cancel's TSE signing runs after the cancellation committed. What the signing returned must reach every row of
 * the batch whatever happens to the caller meanwhile: a till request cancelled right after
 * `SaleSigningGateway.attempt` returns still links the signed TSE transaction to all N cancellation rows and stamps
 * them SIGNED, and the cancellation still reaches the caller. The attempt itself runs to completion too: a caller
 * cancelled as the TSE call starts still gets the batch signed and linked, or queued for Nachsignierung (no sweeper
 * re-drives a cancellation batch). A FAIL-mode outcome reverts the whole batch: all N lines OPEN again, the batch's
 * cancellation rows gone, and 503 `TSE_SIGNING_FAILED` — attached as suppressed to the caller's cancellation when the
 * caller was cancelled meanwhile.
 *
 * On TestDb (step 5 S4e): the simulated TSE transaction goes through `TseTransactionRepository`, rows are read with SQL.
 */
@Tag("testdb")
@DisplayName("cancelOrderItems records the signing outcome after the caller is cancelled")
class CancelSigningAfterCancellationTest {
    private val deviceId = "cancel-signing-after-cancel-device"

    /** Every Nachsignierung queue entry, as (reference id, entity type). */
    private fun TestDbScope.queueEntries(): List<Pair<String, TseEntityType>> =
        sql.rows("SELECT reference_id, entity_type FROM tse_signing_queue ORDER BY id").map {
            it["reference_id"] as String to TseEntityType.valueOf(it["entity_type"] as String)
        }

    /** Every cancellation row, by id: (batch id, linked TSE transaction id, signing status). */
    private fun TestDbScope.cancellations(): List<Triple<String?, Long?, TseSigningStatus>> =
        sql.rows("SELECT batch_id, tse_transaction_id, tse_signing_status FROM cancellation ORDER BY id").map {
            Triple(it["batch_id"] as String?, it.longOrNull("tse_transaction_id"), TseSigningStatus.valueOf(it["tse_signing_status"] as String))
        }

    private fun TestDbScope.statusesOf(lineIds: List<Long>): List<ItemStatus> =
        lineIds.map { ItemStatus.valueOf(sql.string("SELECT item_status FROM t_order_item WHERE id = ?", it)!!) }

    /** A SIGNED attempt with a fresh simulated TSE transaction numbered [number]. */
    private fun TestDbScope.signedAttempt(
        request: SaleSigningRequest,
        number: Long,
    ): SaleSigningAttempt {
        val tx = seed.simulatedTseTransaction("SIM-CSA", number, "Bestellung-V1", request.referenceId, request.entityType.name)
        return SaleSigningAttempt(tx, TseSigningStatus.SIGNED, enqueue = false, rethrow = null, lateReason = null, lateReasonText = null)
    }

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

    @Test
    fun `a caller cancelled after the signing still gets the signature linked to every row, and sees the cancellation`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CSA", deviceId, lines = 3)
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        val attempt = db.signedAttempt(request, 42L)
                        signedId = checkNotNull(attempt.transaction).id
                        checkNotNull(caller).cancel()
                        attempt
                    }
                val service = OrderItemServiceRig.orderItemService(signing = signing)

                val failure =
                    runBlocking {
                        val call =
                            async(start = CoroutineStart.LAZY) {
                                service.cancelOrderItems(seed.lineIds, seed.cancellerId, deviceId, "after-cancel test", seed.tableId)
                            }
                        caller = call
                        call.start()
                        runCatching { call.await() }.exceptionOrNull()
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(1, signing.requests.size, "the batch is signed once")
                val rows = db.cancellations()
                assertEquals(3, rows.size, "one cancellation row per line")
                assertEquals(setOf(signing.requests.single().referenceId), rows.map { it.first }.toSet(), "one batch")
                assertEquals(List(3) { signedId }, rows.map { it.second }, "the signed TSE transaction is linked to every row")
                assertEquals(List(3) { TseSigningStatus.SIGNED }, rows.map { it.third })
                assertEquals(List(3) { ItemStatus.CANCELLED }, db.statusesOf(seed.lineIds))
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode outcome reverts every line of the batch and answers 503`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CSF", deviceId, lines = 3)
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
                val service = OrderItemServiceRig.orderItemService(signing = signing)

                val error =
                    assertFailsWith<PosException> {
                        runBlocking { service.cancelOrderItems(seed.lineIds, seed.cancellerId, deviceId, "fail-mode test", seed.tableId) }
                    }

                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, error.code)
                assertEquals(HttpStatusCode.ServiceUnavailable, error.httpStatus)
                assertEquals(0L, db.sql.long("SELECT count(*) FROM cancellation"), "the batch's cancellation rows are deleted")
                assertEquals(List(3) { ItemStatus.OPEN }, db.statusesOf(seed.lineIds), "every line is OPEN again")
            },
        ) { _, _ -> }

    @Test
    fun `a caller cancelled as the attempt starts still gets every row signed and linked`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CSS", deviceId, lines = 3)
                var caller: Job? = null
                var signedId = 0L
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) { request ->
                        // Cancelled before the TSE did anything; the attempt suspends, as a real TSE call does.
                        checkNotNull(caller).cancel()
                        yield()
                        db.signedAttempt(request, 44L).also { signedId = checkNotNull(it.transaction).id }
                    }
                val service = OrderItemServiceRig.orderItemService(signing = signing)

                val failure =
                    cancellableCall({ caller = it }) {
                        service.cancelOrderItems(seed.lineIds, seed.cancellerId, deviceId, "cancelled-at-start test", seed.tableId)
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                assertEquals(1, signing.requests.size, "the batch is attempted once")
                val rows = db.cancellations()
                assertEquals(List(3) { signedId }, rows.map { it.second }, "the signed TSE transaction is linked to every row")
                assertEquals(List(3) { TseSigningStatus.SIGNED }, rows.map { it.third })
            },
        ) { _, _ -> }

    @Test
    fun `a caller cancelled as a queued attempt starts still gets the batch queued`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CSQ", deviceId, lines = 3)
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        checkNotNull(caller).cancel()
                        yield()
                        SaleSigningAttempt(
                            transaction = null,
                            status = TseSigningStatus.QUEUED,
                            enqueue = true,
                            rethrow = null,
                            lateReason = TseLateSigningReason.TSE_UNAVAILABLE,
                            lateReasonText = "device unreachable",
                        )
                    }
                val service = OrderItemServiceRig.orderItemService(signing = signing)

                val failure =
                    cancellableCall({ caller = it }) {
                        service.cancelOrderItems(seed.lineIds, seed.cancellerId, deviceId, "queued-at-start test", seed.tableId)
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                // The queue marks the queued Vorgang PENDING itself; what tells it apart from a stranded one is the entry.
                assertEquals(List(3) { TseSigningStatus.PENDING }, db.cancellations().map { it.third }, "the queue marked every row PENDING")
                assertEquals(
                    listOf(signing.requests.single().referenceId to TseEntityType.CANCELLATION),
                    db.queueEntries(),
                    "the batch has its one Nachsignierung queue entry",
                )
            },
        ) { _, _ -> }

    @Test
    fun `a FAIL-mode outcome still reverts the batch when the caller is cancelled as the attempt starts`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CSX", deviceId, lines = 3)
                var caller: Job? = null
                val signing =
                    RecordingSaleSigning(GlobalContext.get().get()) {
                        checkNotNull(caller).cancel()
                        yield()
                        SaleSigningAttempt(
                            transaction = null,
                            status = TseSigningStatus.FAILED,
                            enqueue = false,
                            rethrow = PosException(PosErrorCode.TSE_SIGNING_FAILED, HttpStatusCode.ServiceUnavailable, "device unreachable"),
                            lateReason = null,
                            lateReasonText = null,
                        )
                    }
                val service = OrderItemServiceRig.orderItemService(signing = signing)

                val failure =
                    cancellableCall({ caller = it }) {
                        service.cancelOrderItems(seed.lineIds, seed.cancellerId, deviceId, "fail-at-start test", seed.tableId)
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                val rejection =
                    generateSequence<Throwable>(failure) { it.cause }
                        .flatMap { it.suppressed.asSequence() }
                        .filterIsInstance<PosException>()
                        .singleOrNull()
                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, rejection?.code, "the FAIL-mode rejection rides along")
                assertEquals(0L, db.sql.long("SELECT count(*) FROM cancellation"), "the batch's cancellation rows are deleted")
                assertEquals(List(3) { ItemStatus.OPEN }, db.statusesOf(seed.lineIds), "every line is OPEN again")
            },
        ) { _, _ -> }
}
