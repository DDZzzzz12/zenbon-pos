package org.example.project.features.tse

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.bill.mapper.forSale
import org.example.project.features.tse.domain.models.NewTseSigningQueueEntry
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.formatter.currentInstant
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.getTimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

/**
 * TSER-9 (round-3 audit): bill signing is two transactions — Phase 1 commits the bill with the
 * default `tseSigningStatus = PENDING`, Phase 2 signs on the TSE and enqueues for Nachsignieren.
 * A crash between the two (or an enqueue failure) strands the bill PENDING with NO queue row.
 * The Nachsignieren worker only ever processes queue rows, so nothing would ever sign it — the
 * bill stays unsigned forever while the DSFinV-K export promises a "Nachsignierung ausstehend".
 *
 * These tests pin the sweeper that reconciles PENDING bills against the queue: it enqueues the
 * orphans (rebuilding byte-identical processData via the shared KassenbelegInput.forSale and
 * ProcessDataBuilder.buildKassenbeleg, the live sale's own build),
 * never double-enqueues a bill that already has a queue row, and never touches a bill still inside
 * the grace period (which the normal signing path is expected to enqueue itself).
 */
@Tag("testdb")
@DisplayName("TsePendingSweeper — enqueues PENDING bills stranded without a queue row (TSER-9)")
@OptIn(ExperimentalTime::class)
class TsePendingSweeperTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** Every queue row, of every entity type. Requires an ambient transaction. */
    private fun allQueueRows() = TseEntityType.entries.flatMap { db.fiscal.queueRepository().findByEntityType(it, limit = 1_000) }

    private fun sweeper() = db.fiscal.pendingSweeper(db.fiscal.queueService(HealthyFakeTseSignProvider(), NoOpTransactionAuditService()))

    /**
     * Seeds a forward-sale bill that is PENDING, unsigned, has a terminal (clientId) and a cash
     * payment, aged [ageMinutes] behind now. Returns the bill id and its expected processData.
     */
    private fun seedPendingBill(
        tag: String,
        billNumber: String,
        clientId: String,
        ageMinutes: Long,
    ): Pair<Long, String> {
        var billId = 0L
        var expectedProcessData = ""
        val admin = db.seed.admin(employeeNumber = "SWP_$tag", username = "swp_$tag")
        val cash = db.seed.paymentType("Cash_$tag", isCash = true)
        val tws = db.seed.tableWithSession("T$tag") // table_number column max length 10
        val ts = currentInstant().minus(ageMinutes.minutes).toLocalDateTime(getTimeZone())

        val terminal =
            db.seed.rows.insert(
                "terminals",
                "device_id" to "dev_$tag",
                "terminal_id" to clientId,
                "registered_at" to currentTimeStamp(),
                "last_seen_at" to currentTimeStamp(),
                // A3 Task 4: the sweeper now refuses to re-sign under a non-fiscal/unregistered
                // terminal; this fixture models a properly-provisioned fiscal + TSE-registered one
                // so these tests keep exercising grace-period/dedup/processData behavior, not the guard.
                "tse_client_registered" to true,
            )

        billId =
            db.seed.billRow(
                employeeId = admin.id,
                sessionId = tws.sessionId,
                billNumber = billNumber,
                billAmount = "10.00",
                startTime = ts,
                status = TseSigningStatus.PENDING,
                terminalId = terminal,
            )
        db.seed.paymentRow(billId, cash.id, "10.00", ts)
        db.seed.read {
            // The processData the live signing path would have produced — the sweeper must match it.
            val records = db.fiscal.billRepositories()
            expectedProcessData =
                ProcessDataBuilder.buildKassenbeleg(
                    KassenbelegInput.forSale(
                        records.bills.findRecord(billId)!!,
                        records.vatDetails.byBill(billId),
                        records.payments.byBill(billId),
                    ),
                )
        }
        return billId to expectedProcessData
    }

    @Test
    fun `a PENDING bill older than the grace period with no queue row is enqueued with rebuilt processData`() {
        val (billId, expectedProcessData) =
            seedPendingBill(
                tag = "A",
                billNumber = "SWEEP-A",
                clientId = "POS-SWEEP-1",
                ageMinutes = 30, // well beyond the 10-minute grace period
            )

        val count = runBlocking { sweeper().sweep() }

        assertEquals(1, count, "the single stranded PENDING bill must be enqueued")

        val entry =
            db.seed.write {
                allQueueRows().firstOrNull {
                    it.referenceId == billId.toString() && it.entityType == TseEntityType.BILL
                }
            }
        assertNotNull(entry, "a queue row (entityType BILL, referenceId = bill id) must now exist")
        assertEquals(TseEntityType.BILL, entry.entityType)
        assertEquals(billId.toString(), entry.referenceId)
        assertEquals("POS-SWEEP-1", entry.clientId, "the clientId must come from the bill's terminal")
        assertEquals(
            expectedProcessData,
            entry.processData,
            "the sweeper must rebuild BYTE-IDENTICAL processData via the shared forSale build",
        )
    }

    @Test
    fun `a PENDING bill that already has a queue row is not enqueued twice`() {
        val (billId, _) =
            seedPendingBill(
                tag = "B",
                billNumber = "SWEEP-B",
                clientId = "POS-SWEEP-2",
                ageMinutes = 30,
            )

        // Pre-existing queue row: the worker path already owns this Vorgang.
        db.seed.write {
            val repository = db.fiscal.queueRepository()
            val row =
                repository.create(
                    NewTseSigningQueueEntry(
                        referenceId = billId.toString(),
                        entityType = TseEntityType.BILL,
                        processType = "Kassenbeleg-V1",
                        processData = "PRE-EXISTING",
                        clientId = "POS-SWEEP-2",
                        priority = 1,
                    ),
                )
            repository.updateStatus(row.id, TseSigningStatus.QUEUED)
        }

        val count = runBlocking { sweeper().sweep() }

        assertEquals(0, count, "an already-queued bill must not be swept")
        val rows =
            db.seed.write {
                allQueueRows().filter { it.referenceId == billId.toString() }
            }
        assertEquals(1, rows.size, "no duplicate queue row may be created")
        assertEquals("PRE-EXISTING", rows.single().processData, "the existing row must be untouched")
    }

    @Test
    fun `a PENDING bill newer than the grace period is skipped`() {
        val (billId, _) =
            seedPendingBill(
                tag = "C",
                billNumber = "SWEEP-C",
                clientId = "POS-SWEEP-3",
                ageMinutes = 1, // inside the 10-minute grace period
            )

        val count = runBlocking { sweeper().sweep() }

        assertEquals(0, count, "a bill inside the grace period must not be swept (the signing path owns it)")
        val entry =
            db.seed.write {
                allQueueRows().firstOrNull { it.referenceId == billId.toString() }
            }
        assertNull(entry, "no queue row may be created for a bill still inside the grace period")
    }

    @Test
    fun `stranded bills are enqueued in id order`() {
        val ids =
            listOf("D", "E", "F").mapIndexed { index, tag ->
                seedPendingBill(tag = tag, billNumber = "SWEEP-$tag", clientId = "POS-SWEEP-$tag", ageMinutes = 30L + index).first
            }

        val count = runBlocking { sweeper().sweep() }

        assertEquals(3, count, "all three stranded PENDING bills must be enqueued")
        val referencesInQueueOrder =
            db.seed.write {
                allQueueRows().filter { it.entityType == TseEntityType.BILL }.sortedBy { it.id }.map { it.referenceId }
            }
        assertEquals(ids.sorted().map { it.toString() }, referencesInQueueOrder, "the sweep enqueues in ascending bill id")
    }

    @Test
    fun `a bill signed between the scan and its transaction is left alone`() {
        val (billId, _) =
            seedPendingBill(
                tag = "G",
                billNumber = "SWEEP-G",
                clientId = "POS-SWEEP-G",
                ageMinutes = 30,
            )
        val sweeper = sweeper()

        val scanned = runBlocking { sweeper.strandedBillIds() }
        assertEquals(listOf(billId), scanned, "the scan must find the stranded bill")
        // The live path signs it after the scan, before the sweeper's per-bill transaction.
        db.seed.rows.update("bill", set = mapOf("tse_signing_status" to TseSigningStatus.SIGNED), where = mapOf("id" to billId))
        val enqueued = runBlocking { sweeper.sweepBill(billId) }

        assertEquals(false, enqueued, "a bill signed since the scan must not be enqueued")
        val entry = db.seed.write { allQueueRows().firstOrNull { it.referenceId == billId.toString() } }
        assertNull(entry, "no queue row may be created for a bill signed since the scan")
    }

    private open class HealthyFakeTseSignProvider : TseSignProvider {
        override suspend fun quickSign(
            processType: String,
            processData: String,
            clientId: String,
        ): TseDto.SignResultDto = throw NotImplementedError()

        override suspend fun startTransaction(
            processType: String,
            clientId: String,
        ): TseDto.TransactionStartResultDto = throw NotImplementedError()

        override suspend fun updateTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
        ): TseDto.SignResultDto = throw NotImplementedError()

        override suspend fun finishTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
            processType: String,
        ): TseDto.SignResultDto = throw NotImplementedError()

        override suspend fun checkHealth(): TseDto.HealthCheckResultDto =
            TseDto.HealthCheckResultDto(
                healthy = true,
                initialized = true,
                validTime = true,
                passedSelfTest = true,
                remainingSignatures = 1_000L,
                availableCapacity = 1_000L,
            )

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
