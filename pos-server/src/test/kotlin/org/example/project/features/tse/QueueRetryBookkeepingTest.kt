package org.example.project.features.tse

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.tse.data.service.TseSigningQueueServiceImpl
import org.example.project.features.tse.data.service.TseVorgangStatusWriter
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.fiscal.tseTransactions
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B1, second half: `processEntry` caught only [org.example.project.infrastructure.errors.PosException].
 *
 * A NON-PosException raised while persisting the signature — the `ExposedSQLException` the
 * over-long `process_data_hash` used to produce — escaped the OUTER `dbQuery`, taking
 * `markAsProcessing` and the retry bookkeeping down with it in the rollback. `retryCount` never
 * incremented and the entry stayed PENDING, so `findReadyForProcessing` handed the worker the
 * same entry on the next cycle: a successful `quickSign` on the TSE every
 * `RETRY_INTERVAL_SECONDS`, discarded each time, forever.
 *
 * That burns the device's finite signature budget and never raises an alarm, because the entry
 * can never reach FAILED. Widening the column (first half) removes today's trigger; this guard
 * makes any future persistence failure self-limiting instead of unbounded.
 */
@Tag("testdb")
@DisplayName("Queue retry bookkeeping survives a non-PosException (B1)")
class QueueRetryBookkeepingTest {
    private lateinit var db: TestDbScope

    private companion object {
        /** The codes meaning the device was never reached (B6(a)). */
        val DEVICE_NOT_REACHED =
            listOf(
                PosErrorCode.TSE_CONNECTION_FAILED,
                PosErrorCode.TSE_UNREACHABLE,
                PosErrorCode.TSE_HARDWARE_NOT_FOUND,
                PosErrorCode.TSE_INVALID_MOUNT_POINT,
                PosErrorCode.TSE_NOT_OPERATIONAL,
            )
    }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
        db.close()
    }

    @Test
    fun `a non-PosException increments retryCount instead of rolling it back`() {
        val service =
            db.fiscal.queueService(ExplodingSignProvider(), NoOpTransactionAuditService())

        val entryId =
            runBlocking {
                service
                    .enqueue(
                        referenceId = "42",
                        entityType = TseEntityType.ORDER,
                        processType = "Bestellung-V1",
                        processData = "1;\"Eisbecher\";3.99",
                        clientId = "TERM-B1",
                        reason = TseLateSigningReason.TSE_UNAVAILABLE,
                        reasonText = "test",
                    ).id
            }

        // Must not propagate: the worker has to keep draining the rest of the batch.
        runCatching { runBlocking { service.processEntry(entryId) } }

        db.seed.write {
            val entry = db.fiscal.queueRepository().findById(entryId)!!
            assertEquals(
                1,
                entry.retryCount,
                "a failed attempt must be COUNTED — if the bookkeeping rolls back with the " +
                    "exception, the worker re-signs the same payload on the TSE every cycle forever",
            )
            assertNotEquals(
                "PENDING",
                entry.signingStatus.name,
                "the entry must leave PENDING, or findReadyForProcessing hands it straight back",
            )
        }
    }

    /**
     * The Vorgang's SIGNED status is written in the same transaction as the queue's own bookkeeping, and a database
     * failure there is no longer swallowed: it fails the whole write. The signature is already committed, so the
     * failure is counted like any other and the next attempt adopts the stored signature without calling the device.
     */
    @Test
    fun `a failing status write after signing is counted and the next attempt adopts`() {
        val device = ScriptedTseSignProvider()
        val statusWriter = failingOnceOnSigned()
        val service = db.fiscal.queueService(device, NoOpTransactionAuditService(), statusWriter = statusWriter)
        val entryId =
            runBlocking {
                service
                    .enqueue(
                        referenceId = "42",
                        entityType = TseEntityType.BILL,
                        processType = "Kassenbeleg-V1",
                        processData = "Beleg^3.99_0.00_0.00_0.00_0.00^3.99:Bar",
                        clientId = "TERM-B1",
                        reason = TseLateSigningReason.TSE_UNAVAILABLE,
                        reasonText = "test",
                    ).id
            }

        val first = runBlocking { service.processEntry(entryId) }

        assertEquals(TseSigningStatus.QUEUED, first.signingStatus, "the failed bookkeeping is a failed attempt")
        assertEquals(1, first.retryCount)
        assertEquals(listOf("start", "finish:100:Kassenbeleg-V1"), device.calls)
        val stored = db.tseTransactions().map { it.state }
        assertEquals(listOf(TseTransactionState.FINISHED), stored, "the signature itself was committed before the failure")

        val second = runBlocking { service.processEntry(entryId) }

        assertEquals(TseSigningStatus.SIGNED, second.signingStatus)
        assertEquals(listOf("start", "finish:100:Kassenbeleg-V1"), device.calls, "the stored signature is adopted, the device is not called again")
        assertEquals(1, db.count("tse_transaction"))
    }

    /**
     * B6(a): an attempt whose device was never reached is not counted. The entry stays QUEUED with its retry count, the
     * error is recorded, and the next try is five minutes later on the shop clock, so an outage never turns it FAILED,
     * even at its last allowed retry.
     */
    @Test
    fun `an attempt that never reached the device is not counted and waits five shop minutes`() {
        val shop = FixedShopClock(LocalDateTime.parse("2026-03-05T09:00"))
        registerTimeProvider(shop)
        val device = ScriptedTseSignProvider()
        val service = db.fiscal.queueService(device, NoOpTransactionAuditService())
        val entryId = enqueueBill(service, "43")
        db.seed.write { db.seed.rows.update("tse_signing_queue", set = mapOf("max_retries" to 1), where = mapOf("id" to entryId)) }

        for (code in DEVICE_NOT_REACHED) {
            device.failNext("start", PosException(code, HttpStatusCode.ServiceUnavailable, "not reached: ${code.name}"))
            val after = runBlocking { service.processEntry(entryId) }

            assertEquals(TseSigningStatus.QUEUED, after.signingStatus, "$code must not fail the entry")
            assertEquals(0, after.retryCount, "$code is not a counted attempt")
            assertEquals(code.name, after.lastErrorCode)
            assertEquals("not reached: ${code.name}", after.lastError)
        }
        val stored = db.seed.write { db.fiscal.queueRepository().findById(entryId)!! }
        assertEquals(LocalDateTime.parse("2026-03-05T09:05"), stored.nextRetryAt, "five minutes on the shop clock")
    }

    /** B6(a): a timeout reached the device, so it still counts, and at the last retry it fails the entry. */
    @Test
    fun `a timeout still counts and a FAILED entry counts its last attempt`() {
        val device = ScriptedTseSignProvider()
        val service = db.fiscal.queueService(device, NoOpTransactionAuditService())
        val entryId = enqueueBill(service, "44")
        db.seed.write { db.seed.rows.update("tse_signing_queue", set = mapOf("max_retries" to 2), where = mapOf("id" to entryId)) }

        device.failNext("start", PosException(PosErrorCode.TSE_COMMUNICATION_TIMEOUT, HttpStatusCode.GatewayTimeout, "lost"))
        val first = runBlocking { service.processEntry(entryId) }
        assertEquals(TseSigningStatus.QUEUED, first.signingStatus)
        assertEquals(1, first.retryCount)

        device.failNext("start", PosException(PosErrorCode.TSE_TRANSACTION_START_FAILED, HttpStatusCode.ServiceUnavailable, "refused"))
        val second = runBlocking { service.processEntry(entryId) }
        assertEquals(TseSigningStatus.FAILED, second.signingStatus)
        assertEquals(2, second.retryCount, "B6 6(d): the last, failing attempt is counted, so the entry shows 2/2")
        assertEquals(PosErrorCode.TSE_TRANSACTION_START_FAILED.name, second.lastErrorCode)
    }

    /**
     * A FAILED entry's count is at its maximum, so an operator's retry must allow one more counted attempt, as it did
     * when the last attempt was not counted: refused again, it shows 3/3; signed, it is SIGNED.
     */
    @Test
    fun `an operator retry of a FAILED entry gets one more counted attempt`() {
        val device = ScriptedTseSignProvider()
        val service = db.fiscal.queueService(device, NoOpTransactionAuditService())
        val entryId = enqueueBill(service, "46")
        db.seed.write { db.seed.rows.update("tse_signing_queue", set = mapOf("max_retries" to 2), where = mapOf("id" to entryId)) }
        repeat(2) {
            device.failNext("start", PosException(PosErrorCode.TSE_TRANSACTION_START_FAILED, HttpStatusCode.ServiceUnavailable, "refused"))
            runBlocking { service.processEntry(entryId) }
        }

        device.failNext("start", PosException(PosErrorCode.TSE_TRANSACTION_START_FAILED, HttpStatusCode.ServiceUnavailable, "refused"))
        val refused = runBlocking { service.retryEntry(entryId) }
        assertEquals(TseSigningStatus.FAILED, refused.signingStatus)
        assertEquals(3 to 3, refused.retryCount to refused.maxRetries)

        val signed = runBlocking { service.retryEntry(entryId) }
        assertEquals(TseSigningStatus.SIGNED, signed.signingStatus)
        assertEquals(3 to 4, signed.retryCount to signed.maxRetries)
    }

    /** B4: the retry time of a counted failure is read from the shop clock, not the wall clock. */
    @Test
    fun `a counted failure's back-off is measured on the shop clock`() {
        registerTimeProvider(FixedShopClock(LocalDateTime.parse("2026-03-05T09:00")))
        val device = ScriptedTseSignProvider()
        val service = db.fiscal.queueService(device, NoOpTransactionAuditService())
        val entryId = enqueueBill(service, "45")

        device.failNext("start", PosException(PosErrorCode.TSE_TRANSACTION_START_FAILED, HttpStatusCode.ServiceUnavailable, "refused"))
        runBlocking { service.processEntry(entryId) }

        val stored = db.seed.write { db.fiscal.queueRepository().findById(entryId)!! }
        assertEquals(1, stored.retryCount)
        assertEquals(LocalDateTime.parse("2026-03-05T09:01"), stored.nextRetryAt, "the first back-off step is one minute")
    }

    @Test
    fun `a manual retry of a SIGNED, CANCELLED or held PROCESSING entry is refused without calling the device`() {
        registerTimeProvider(FixedShopClock(LocalDateTime.parse("2026-03-05T09:00")))
        val device = ScriptedTseSignProvider()
        val service = db.fiscal.queueService(device, NoOpTransactionAuditService())
        val refused =
            listOf(TseSigningStatus.SIGNED, TseSigningStatus.CANCELLED, TseSigningStatus.PROCESSING).mapIndexed { i, status ->
                val entryId = enqueueBill(service, "${50 + i}")
                db.seed.write {
                    // A claim one minute old: the worker still holds it.
                    db.seed.rows.update(
                        "tse_signing_queue",
                        set =
                            mapOf(
                                "signing_status" to status,
                                "last_attempt_at" to LocalDateTime.parse("2026-03-05T08:59"),
                            ),
                        where = mapOf("id" to entryId),
                    )
                }
                status to entryId
            }

        refused.forEach { (status, entryId) ->
            val error = assertFailsWith<PosException> { runBlocking { service.retryEntry(entryId) } }
            assertEquals(HttpStatusCode.Conflict, error.httpStatus, "$status")
            assertEquals(status, db.seed.write { db.fiscal.queueRepository().findById(entryId)!! }.signingStatus, "$status stays as it was")
        }
        assertTrue(device.calls.isEmpty(), "no refused retry reaches the device: ${device.calls}")
    }

    @Test
    fun `a manual retry takes over a PROCESSING entry whose lease expired`() {
        registerTimeProvider(FixedShopClock(LocalDateTime.parse("2026-03-05T09:00")))
        val service = db.fiscal.queueService(ScriptedTseSignProvider(), NoOpTransactionAuditService())
        val entryId = enqueueBill(service, "60")
        db.seed.write {
            db.seed.rows.update(
                "tse_signing_queue",
                set =
                    mapOf(
                        "signing_status" to TseSigningStatus.PROCESSING,
                        "last_attempt_at" to LocalDateTime.parse("2026-03-05T07:00"),
                    ),
                where = mapOf("id" to entryId),
            )
        }

        assertEquals(TseSigningStatus.SIGNED, runBlocking { service.retryEntry(entryId) }.signingStatus)
    }

    @Test
    fun `enqueue finds the waiting entry behind a newer FAILED one instead of opening a second`() {
        val service = db.fiscal.queueService(ScriptedTseSignProvider(), NoOpTransactionAuditService())
        val waiting = enqueueBill(service, "70")
        db.seed.write { db.seed.rows.update("tse_signing_queue", set = mapOf("signing_status" to TseSigningStatus.QUEUED), where = mapOf("id" to waiting)) }
        val failed = enqueueBill(service, "71")
        db.seed.write {
            db.seed.rows.update(
                "tse_signing_queue",
                set = mapOf("reference_id" to "70", "signing_status" to TseSigningStatus.FAILED),
                where =
                    mapOf(
                        "id" to failed,
                    ),
            )
        }

        assertEquals(waiting, enqueueBill(service, "70"))
        assertEquals(2, db.sql.long("SELECT count(*) FROM tse_signing_queue WHERE reference_id = ?", "70"))
    }

    @Test
    fun `cleanup measures the age of an entry on the shop clock`() {
        registerTimeProvider(FixedShopClock(LocalDateTime.parse("2026-03-05T09:00")))
        val service = db.fiscal.queueService(ScriptedTseSignProvider(), NoOpTransactionAuditService())
        val old = enqueueBill(service, "80")
        val recent = enqueueBill(service, "81")
        db.seed.write {
            db.seed.rows.update(
                "tse_signing_queue",
                set =
                    mapOf(
                        "signing_status" to TseSigningStatus.SIGNED,
                        "created_at" to LocalDateTime.parse("2026-01-10T09:00"),
                    ),
                where = mapOf("id" to old),
            )
            // More than 30 days old by the wall clock of any later run, four days old by the shop's.
            db.seed.rows.update(
                "tse_signing_queue",
                set =
                    mapOf(
                        "signing_status" to TseSigningStatus.SIGNED,
                        "created_at" to LocalDateTime.parse("2026-03-01T09:00"),
                    ),
                where = mapOf("id" to recent),
            )
        }

        assertEquals(1, runBlocking { service.cleanupOldEntries(30) })
        db.seed.write {
            assertNull(db.fiscal.queueRepository().findById(old))
            assertNotNull(db.fiscal.queueRepository().findById(recent))
        }
    }

    private fun enqueueBill(
        service: TseSigningQueueServiceImpl,
        reference: String,
    ): Long =
        runBlocking {
            service
                .enqueue(
                    referenceId = reference,
                    entityType = TseEntityType.BILL,
                    processType = "Kassenbeleg-V1",
                    processData = "Beleg^3.99_0.00_0.00_0.00_0.00^3.99:Bar",
                    clientId = "TERM-B6",
                    reason = TseLateSigningReason.TSE_UNAVAILABLE,
                    reasonText = "test",
                ).id
        }

    /** A shop clock that stands still at [now], in the shop zone Europe/Berlin. */
    private class FixedShopClock(
        private val now: LocalDateTime,
    ) : TimeProvider {
        override fun now(): LocalDateTime = now

        override fun getTimeZone(): TimeZone = TimeZone.of("Europe/Berlin")
    }

    /** The real status writer, except that the first SIGNED write on a bill fails as a refused statement does. */
    private fun failingOnceOnSigned(): TseVorgangStatusWriter {
        val real = db.fiscal.billRepositories().bills
        var failed = false
        val bills =
            object : BillRepository by real {
                override fun recordSigning(
                    id: Long,
                    tseTransactionId: Long?,
                    status: TseSigningStatus,
                ): Boolean {
                    if (status == TseSigningStatus.SIGNED && !failed) {
                        failed = true
                        throw SQLException("status write refused")
                    }
                    return real.recordSigning(id, tseTransactionId, status)
                }
            }
        val orders = db.fiscal.orderRepositories()
        return TseVorgangStatusWriter(bills, orders.orders, orders.cancellations, KassenbuchRecordRepositoryImpl(db.engine))
    }

    /** Stands in for the ExposedSQLException the over-long payload used to raise on persist. */
    private class ExplodingSignProvider : TseSignProvider {
        override suspend fun quickSign(
            processType: String,
            processData: String,
            clientId: String,
        ): TseDto.SignResultDto = throw IllegalStateException("persist failed after the TSE signed")

        override suspend fun startTransaction(
            processType: String,
            clientId: String,
        ): TseDto.TransactionStartResultDto = throw UnsupportedOperationException()

        override suspend fun updateTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
        ): TseDto.SignResultDto = throw UnsupportedOperationException()

        override suspend fun finishTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
            processType: String,
        ): TseDto.SignResultDto = throw UnsupportedOperationException()

        override suspend fun checkHealth(): TseDto.HealthCheckResultDto? = null

        override fun isConnected(): Boolean = true

        override fun getCachedMode(): String = "SIMULATION"

        override fun registerConnectionListener() = Unit

        override suspend fun restartConnection(): TseDto.HealthCheckResultDto? = null

        override fun close() = Unit
    }

    private class NoOpTransactionAuditService : TransactionAuditService {
        override suspend fun logTransaction(
            employeeId: String,
            employeeName: String?,
            employeeNumber: String,
            authorizationType: String,
            authorizingManagerId: String,
            operation: String,
            entityType: String,
            entityId: String,
            entityName: String?,
            beforeState: Any?,
            afterState: Any?,
            deviceId: String?,
            ipAddress: String?,
            reason: String?,
            fiscalRecordId: String?,
            metadata: Map<String, Any>?,
            traceId: String?,
        ): String = "AUDIT-NOOP"

        override suspend fun getTransactionLogs(query: TransactionAuditDto.TransactionAuditQueryDto): List<TransactionAuditDto.TransactionAuditLogDto> =
            emptyList()

        override suspend fun getTransactionById(transactionId: String): TransactionAuditDto.TransactionAuditLogDto = throw NotImplementedError()

        override suspend fun getEmployeeTransactions(
            employeeId: String,
            limit: Int,
        ): List<TransactionAuditDto.TransactionAuditLogDto> = emptyList()

        override suspend fun getEntityTransactions(
            entityType: String,
            entityId: String,
        ): List<TransactionAuditDto.TransactionAuditLogDto> = emptyList()

        override suspend fun getPaginatedTransactionLogs(
            query: TransactionAuditDto.PaginatedTransactionAuditQueryDto,
        ): TransactionAuditDto.PaginatedTransactionAuditResponseDto = throw NotImplementedError()
    }
}
