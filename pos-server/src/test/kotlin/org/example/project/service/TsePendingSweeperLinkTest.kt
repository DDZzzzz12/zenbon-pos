package org.example.project.service

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.getTimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

/**
 * A3 Task 3 regression: `TsePendingSweeper` reads the bill's terminal `clientId` to rebuild the signing
 * client for a bill stranded PENDING with no queue row (TSER-9). Before this fix,
 * `BillServiceImpl.createBill` never wrote `bill.terminal`, so that null-check ALWAYS fired and the
 * sweeper silently skipped every real bill it exists to rescue.
 *
 * Unlike [org.example.project.features.tse.TsePendingSweeperTest]'s fixture (which sets
 * `this.terminal = terminal` by hand on a manually-built `Bill.new { ... }`), this test creates the
 * bill via the REAL production `BillServiceImpl.createBill` path and then only simulates the
 * crash-between-phases staleness (PENDING + aged past the grace period) — proving the production
 * code, not the test fixture, is what populates `bill.terminal`. On TestDb; the session is opened for the admin
 * directly (the H2 fixture opened it for the table's cashier and re-owned it).
 */
@Tag("testdb")
@DisplayName("TsePendingSweeper rebuilds a production-created bill's signing client (A3 Task 3)")
@OptIn(ExperimentalTime::class)
class TsePendingSweeperLinkTest {
    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun sweeper(db: TestDbScope) = db.fiscal.pendingSweeper(db.fiscal.queueService(HealthyFakeTseSignProvider(), NoOpTransactionAuditService()))

    @Test
    fun `a bill created via the real createBill path is enqueued once stranded PENDING`() =
        testDbApp(
            setupData = { db ->
                // The TSE mode lives in the process-wide ShopConfigurationManager: a class earlier in the same test JVM
                // can leave it in SIMULATION, and createBill then SIGNS the bill (tse_transaction_id set), which the
                // sweeper rightly skips. Pin DISABLED so createBill leaves it unsigned, as the scenario below assumes.
                db.seed.setTseMode(TseMode.DISABLED)
                val admin = db.seed.admin(employeeNumber = "SWPL_A", username = "swpl_a")
                val cash = db.seed.paymentType("Cash_SWPL", isCash = true)
                val vat19 = db.seed.defaultVatRates().first()
                val tws = db.seed.tableWithSession("SWPL", owner = admin.id)
                val category = db.seed.category("SWPL Cat")
                val product = db.seed.product(category.id, name = "SWPL Product", productNumber = "SWPL_P", price = "20.0000")
                val deviceId = "swpl-device"
                val terminalClientId = "SWPL-CLIENT"
                val now = currentTimeStamp()
                db.seed.rows.insert(
                    "terminals",
                    "device_id" to deviceId,
                    "terminal_id" to terminalClientId,
                    "registered_at" to now,
                    "last_seen_at" to now,
                    // A3 Task 4: the sweeper now refuses to re-sign under a non-fiscal/unregistered
                    // terminal; this test is about the entity-link plumbing, not that guard, so model
                    // a properly-provisioned fiscal + TSE-registered terminal.
                    "tse_client_registered" to true,
                )

                val itemId = db.seed.orderItem(tws.sessionId, product.id, "20.00", vat19, ItemStatus.OPEN)

                val billService = GlobalContext.get().get<BillService>()
                val billId =
                    runBlocking {
                        billService.createBill(
                            employeeId = admin.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(itemId),
                                    billAmount = "20.00",
                                    tips = "0.00",
                                    payments =
                                        listOf(
                                            PaymentDto.PaymentRequest(amount = "20.00", paymentTypeId = cash.id),
                                        ),
                                ),
                        )
                    }.billId

                // Simulate the TSER-9 crash-between-phases scenario on a REAL production-created bill:
                // force it PENDING with no queue row (createBill's own Phase 2 already ran to
                // completion under the test config's DISABLED TSE mode), and backdate past the
                // sweeper's grace period.
                // Backdated on the SAME clock the sweeper's cutoff reads (the shop clock, `currentTimeStamp`), not on
                // the system clock: a class earlier in the JVM that pinned the shop clock must not move one side only.
                val zone = getTimeZone()
                val backdated = currentTimeStamp().toInstant(zone).minus(30.minutes).toLocalDateTime(zone)
                db.seed.rows.update("bill", mapOf("tse_signing_status" to TseSigningStatus.PENDING, "end_time" to backdated), mapOf("id" to billId))

                val count = runBlocking { sweeper(db).sweep() }

                assertEquals(
                    1,
                    count,
                    "the sweeper must enqueue the stranded bill now that createBill persists bill.terminal",
                )

                val entry =
                    db.seed.read {
                        db.fiscal.queueRepository().findByReference(billId.toString(), TseEntityType.BILL)
                    }
                assertNotNull(entry, "a queue row must now exist for the production-created bill")
                assertEquals(
                    terminalClientId,
                    entry.clientId,
                    "the rebuilt queue row's clientId must come from the bill's persisted terminal",
                )
            },
        ) { _, _ -> }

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
