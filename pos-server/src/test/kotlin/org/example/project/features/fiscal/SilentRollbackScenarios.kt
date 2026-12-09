package org.example.project.features.fiscal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.tse.TseSigningQueueDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.domain.models.NewEntryLog
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.product.domain.service.FavouriteProductService
import org.example.project.features.tse.ScriptedTseSignProvider
import org.example.project.features.tse.domain.models.TseEnqueueRequest
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.zBon.data.service.ZBonServiceImpl
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentInstant
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.getTimeZone
import org.koin.core.module.Module
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

/**
 * pgjdbc commits an ABORTED transaction as a silent rollback: after any failed statement Postgres
 * refuses everything until ROLLBACK (25P02), and the driver turns the final COMMIT into a ROLLBACK
 * while reporting success. So a fiscal path that catches an SQL failure inside its transaction and
 * then runs no further statement loses EVERY earlier write of that transaction and still answers
 * as if it had worked. H2 did not abort a transaction on a failed statement, which is why the
 * H2 suite never saw it.
 *
 * Each scenario injects one failing statement at a known swallow site and asserts the one
 * invariant an operator can rely on: the work is either fully committed and reported as done, or
 * fully rolled back and reported as failed. Each scenario opens its own TestDb database (step 5 S4d: the
 * engine that shows the bug, so the H2 twin that only kept the ordering halves is gone) and is driven by
 * [SilentRollbackPostgresTest].
 */
object SilentRollbackScenarios {
    /** A statement every engine rejects at parse time, run on the CURRENT transaction's connection of [engine]. */
    private fun failingStatement(engine: DatabaseEngine): Nothing {
        engine.driver.execute(null, "SELECT broken_column FROM silent_rollback_missing_table", 0)
        error("the failing statement unexpectedly succeeded")
    }

    private val day = listOf(Sale("anna", "1.00"), Sale("bert", "2.00", byCard = true))

    // ---------------------------------------------------------------- Z-Bon: favourites (site 1)

    /** Fails the favourites recalculation the closing triggers. */
    private class FailingFavourites(
        private val engine: DatabaseEngine,
    ) : FavouriteProductService {
        var attempts = 0

        override suspend fun updateFavourites(
            limit: Int,
            periodDays: Int,
        ) {
            attempts++
            engine.transactor.run(write = true) { failingStatement(engine) }
        }

        override suspend fun getFavouritesWithAnalytics(periodDays: Int) = throw NotImplementedError()
    }

    fun `a failing favourites recalculation does not lose the closing`() {
        lateinit var favourites: FailingFavourites
        val outcome = closeTheDay(module { single<FavouriteProductService> { FailingFavourites(get()).also { favourites = it } } })
        assertTrue(favourites.attempts > 0, "the scenario must actually reach the favourites step")
        outcome.requireCommittedBestEffortFailureLogged("favourite")
    }

    // ---------------------------------------------------------------- Z-Bon: report PDF (site 2)

    /**
     * Fails recording the Z-Bon PDF — what a failing document INSERT does. The closing renders the PDF with no
     * transaction open and records it in a transaction of its own, so the failing statement runs in that record
     * transaction, which rolls back whole.
     */
    private class FailingZBonPdf(
        real: KassenbuchDocuments,
        private val engine: DatabaseEngine,
    ) : KassenbuchDocuments by real {
        var attempts = 0

        override fun recordZBonReport(
            rendered: RenderedDocument,
            employeeId: java.util.UUID,
            kassenbuchHeaderId: Long?,
        ): Long {
            attempts++
            failingStatement(engine)
        }
    }

    fun `a failing Z-Bon PDF does not lose the closing`() {
        lateinit var pdf: FailingZBonPdf
        val outcome =
            closeTheDay(
                module {
                    single<KassenbuchDocuments> {
                        FailingZBonPdf(KassenbuchDocumentsImpl(get(), get(), get(), get()), get()).also { pdf = it }
                    }
                },
            )
        assertTrue(pdf.attempts > 0, "the scenario must actually reach the PDF step")
        outcome.requireCommittedBestEffortFailureLogged("PDF")
    }

    // ------------------------------------------------- Z-Bon: transfer-target config read (site 2)

    /**
     * Stands in for [ShopConfigurationManager]'s cache refresh when the 30-minute cache expires
     * mid-closing: a refresh inside the closing's transaction whose SELECT fails, and is swallowed
     * — exactly what `refreshConfiguration` does. Counts the reads that happened inside a transaction.
     */
    private class RefreshingInsideTransaction(
        private val engine: DatabaseEngine,
    ) : IShopConfigurationManager by ShopConfigurationManager {
        var readsInsideTransaction = 0

        override suspend fun getCashBookTransferTargetId(): Long? {
            if (engine.transactor.isInTransaction()) {
                readsInsideTransaction++
                runCatching { failingStatement(engine) }
            }
            return ShopConfigurationManager.getCashBookTransferTargetId()
        }
    }

    fun `the transfer target is read before the closing transaction opens`() {
        lateinit var config: RefreshingInsideTransaction
        val outcome =
            closeTheDay(
                module { single<IShopConfigurationManager> { RefreshingInsideTransaction(get()).also { config = it } } },
                routeTakingsToSafe = true,
            )
        outcome.requireConsistent()
        assertEquals(
            0,
            config.readsInsideTransaction,
            "a config read inside the closing can hit a cache refresh that swallows a failed SELECT",
        )
        assertEquals(HttpStatusCode.Created, outcome.status, outcome.body)
    }

    // ------------------------------------------------------------- TSE queue cancelEntry (site 3)

    /** Fails every transaction-audit append with a statement the engine rejects, on the current transaction. */
    private class FailingAuditRows(
        private val engine: DatabaseEngine,
    ) : AuditWriteRepository {
        override fun insertEntryLog(row: NewEntryLog): Long = failingStatement(engine)

        override fun insertTransactionAudit(row: NewTransactionAudit): Long = failingStatement(engine)
    }

    /**
     * Abandoning a signature leaves a Beleg permanently unsigned (§146a AO); its audit row is the
     * only record of who did it and why. A failed audit insert must therefore fail the cancel —
     * the entry stays queued and the operator sees an error — never commit the abandonment
     * unrecorded, nor (on Postgres) report a cancel that was silently rolled back.
     */
    fun `a failing audit insert fails the cancel visibly`() {
        TestDbScope.open().use { db ->
            // The TSE_QUEUE_CANCELLED row is appended inside the cancel's transaction, through the audit write
            // repository: that append is where the failing statement goes.
            val service =
                db.fiscal.queueService(UnusedTse, db.fiscal.auditService(), auditRows = FailingAuditRows(db.engine))
            val entryId =
                runBlocking {
                    service
                        .enqueue(
                            referenceId = "77",
                            entityType = TseEntityType.BILL,
                            processType = "Kassenbeleg-V1",
                            processData = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
                            clientId = "TERM-SILENT",
                            reason = TseLateSigningReason.TSE_UNAVAILABLE,
                            reasonText = "test",
                        ).id
                }

            val cancel = runCatching { runBlocking { service.cancelEntry(entryId, employeeId = "emp-7", reason = "device replaced") } }
            val status =
                db.seed.read {
                    db.fiscal
                        .queueRepository()
                        .findById(entryId)!!
                        .signingStatus
                }
            val auditRows = auditRowCount(db, "TSE_QUEUE_CANCELLED")

            if (cancel.isSuccess && status != TseSigningStatus.CANCELLED) {
                fail("cancelEntry reported success but the cancel was rolled back (status $status) — a silent rollback")
            }
            assertTrue(cancel.isFailure, "an abandonment whose audit row could not be written must not succeed")
            assertTrue(status != TseSigningStatus.CANCELLED, "the failed cancel must leave the entry as it was, got $status")
            assertEquals(0L, auditRows)
        }
    }

    private fun auditRowCount(
        db: TestDbScope,
        operation: String,
    ): Long = db.sql.long("SELECT count(*) FROM transaction_audit_log WHERE operation = ?", operation)

    // ----------------------------------------------------- TSE queue: TSE_QUEUE_SIGNED after commit

    /**
     * The real audit service, except that the `TSE_QUEUE_SIGNED` append runs a failing statement on the transaction
     * it is called in (the current one when there is one, else its own): where the append sits decides whether the
     * failure can reach the signed bookkeeping.
     */
    private class FailingQueueSignedAudit(
        private val real: TransactionAuditService,
        private val engine: DatabaseEngine,
    ) : TransactionAuditService by real {
        var attempts = 0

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
        ): String {
            if (operation != "TSE_QUEUE_SIGNED") {
                return real.logTransaction(
                    employeeId = employeeId,
                    employeeName = employeeName,
                    employeeNumber = employeeNumber,
                    authorizationType = authorizationType,
                    authorizingManagerId = authorizingManagerId,
                    operation = operation,
                    entityType = entityType,
                    entityId = entityId,
                    entityName = entityName,
                    beforeState = beforeState,
                    afterState = afterState,
                    deviceId = deviceId,
                    ipAddress = ipAddress,
                    reason = reason,
                    fiscalRecordId = fiscalRecordId,
                    metadata = metadata,
                    traceId = traceId,
                )
            }
            attempts++
            return engine.transactor.run(write = true) { failingStatement(engine) }
        }
    }

    /**
     * Ruling 3: `TSE_QUEUE_SIGNED` is appended after the signed bookkeeping commits, best effort. While it was
     * appended inside that transaction and its failure caught, Postgres committed the aborted transaction as a
     * silent rollback: the queue reported SIGNED while the entry, the bill's status and link and the late-signing
     * stamp were all gone, and the signature sat on the device with no record of it.
     */
    fun `a failing TSE_QUEUE_SIGNED audit does not roll back the signed bookkeeping`() {
        TestDbScope.open().use { db ->
            val billId = seedQueuedBill(db)
            val audit = FailingQueueSignedAudit(db.fiscal.auditService(), db.engine)
            val service = db.fiscal.queueService(ScriptedTseSignProvider(), audit)
            val entryId =
                runBlocking {
                    service
                        .enqueue(
                            referenceId = billId.toString(),
                            entityType = TseEntityType.BILL,
                            processType = "Kassenbeleg-V1",
                            processData = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
                            clientId = "POS-1",
                            reason = TseLateSigningReason.TSE_UNAVAILABLE,
                            reasonText = "test",
                        ).id
                }

            val reported = runBlocking { service.processEntry(entryId) }.signingStatus
            val stored =
                db.seed.read {
                    db.fiscal
                        .queueRepository()
                        .findById(entryId)!!
                        .signingStatus
                }
            val bill =
                db.sql.rows("SELECT tse_signing_status, tse_transaction_id FROM bill WHERE id = ?", billId).single().let {
                    TseSigningStatus.valueOf(it["tse_signing_status"] as String) to it["tse_transaction_id"]
                }
            val signedAt =
                db.seed.read {
                    db.fiscal
                        .lateSigning()
                        .noteFor(TseEntityType.BILL, billId.toString())
                        ?.signedAt
                }
            val auditRows = auditRowCount(db, "TSE_QUEUE_SIGNED")

            assertTrue(audit.attempts > 0, "the scenario must actually reach the TSE_QUEUE_SIGNED append")
            if (reported == TseSigningStatus.SIGNED && stored != TseSigningStatus.SIGNED) {
                fail("processEntry reported SIGNED but the bookkeeping was rolled back (entry $stored) — a silent rollback")
            }
            assertEquals(TseSigningStatus.SIGNED, reported)
            assertEquals(TseSigningStatus.SIGNED, stored, "the entry")
            assertEquals(TseSigningStatus.SIGNED, bill.first, "the bill's status")
            assertTrue(bill.second != null, "the bill's TSE link")
            assertTrue(signedAt != null, "the late-signing stamp")
            assertEquals(0L, auditRows)
        }
    }

    /** A QUEUED bill with no TSE transaction, as a failed live signing leaves it; returns its id. */
    private fun seedQueuedBill(db: TestDbScope): Long {
        val admin = db.seed.admin(employeeNumber = "SRQ_1", username = "srq_1")
        db.seed.shop()
        val session = db.seed.tableWithSession("SRQ1")
        return db.seed.billRow(
            employeeId = admin.id,
            sessionId = session.sessionId,
            billNumber = "SRQ-1",
            billAmount = "10.00",
            startTime = currentTimeStamp(),
            status = TseSigningStatus.QUEUED,
        )
    }

    // ---------------------------------------------------------------- TSE pending sweeper (sweep)

    /**
     * The real queue service, except that every enqueue of [failingReference] runs a failing
     * statement. Every one, not just the first: Exposed re-runs a top-level transaction that threw an
     * SQL error, so a fake that failed once would succeed on the retry.
     */
    private class FailingEnqueueFor(
        private val real: TseSigningQueueService,
        private val failingReference: String,
        private val engine: DatabaseEngine,
    ) : TseSigningQueueService by real {
        var calls = 0

        override fun enqueueInTransaction(request: TseEnqueueRequest): TseSigningQueueDto.QueueEntryResponseDto {
            calls++
            if (request.referenceId == failingReference) failingStatement(engine)
            return real.enqueueInTransaction(request)
        }
    }

    /**
     * Two bills stranded PENDING without a queue row; enqueuing one of them fails. The other bill
     * must stay enqueued, and what the sweeper reports must be what is stored —
     * on Postgres the failure used to roll back the whole cycle while it reported one bill queued.
     */
    fun `one failing enqueue does not undo the rest of the sweep`() {
        TestDbScope.open().use { db ->
            val queued = seedStrandedBill(db, "A")
            val failing = seedStrandedBill(db, "B")
            val queue =
                FailingEnqueueFor(
                    db.fiscal.queueService(UnusedTse, db.fiscal.auditService()),
                    failingReference = failing.toString(),
                    engine = db.engine,
                )
            val reported = runBlocking { db.fiscal.pendingSweeper(queue).sweep() }
            val stored = db.sql.strings("SELECT reference_id FROM tse_signing_queue ORDER BY id")

            assertTrue(queue.calls >= 2, "the scenario must reach both bills")
            assertEquals(reported, stored.size, "the sweeper reported $reported enqueued but $stored were committed")
            assertEquals(listOf(queued.toString()), stored, "the healthy bill stays enqueued, the failing one is not")
        }
    }

    /** A forward-sale bill, PENDING and unsigned, closed an hour ago on a TSE-registered till; returns its id. */
    @OptIn(ExperimentalTime::class)
    private fun seedStrandedBill(
        db: TestDbScope,
        tag: String,
    ): Long {
        val admin = db.seed.admin(employeeNumber = "SRS_$tag", username = "srs_$tag")
        val cash = db.seed.paymentType("Cash_SRS_$tag", isCash = true)
        val session = db.seed.tableWithSession("SRS$tag")
        val closedAt = currentInstant().minus(60.minutes).toLocalDateTime(getTimeZone())
        val till =
            db.seed.rows.insert(
                "terminals",
                "device_id" to "dev_srs_$tag",
                "terminal_id" to "TERM-SRS-$tag",
                "registered_at" to currentTimeStamp(),
                "last_seen_at" to currentTimeStamp(),
                "tse_client_registered" to true,
            )
        val bill =
            db.seed.billRow(
                employeeId = admin.id,
                sessionId = session.sessionId,
                billNumber = "SRS-$tag",
                billAmount = "10.00",
                startTime = closedAt,
                status = TseSigningStatus.PENDING,
                terminalId = till,
            )
        db.seed.paymentRow(bill, cash.id, "10.00", closedAt)
        return bill
    }

    // ---------------------------------------------------------------------------- shared plumbing

    /** The closing's response, what the database holds afterwards and what [ZBonServiceImpl] logged. */
    private data class ClosingOutcome(
        val status: HttpStatusCode,
        val body: String,
        val zBons: Long,
        val aggregates: Long,
        val logged: List<ILoggingEvent>,
    ) {
        /** Fully committed and reported as done, or fully rolled back and reported as failed. */
        fun requireConsistent() {
            if (status == HttpStatusCode.Created) {
                assertEquals(1L, zBons, "the closing answered 201 but no Z-Bon was committed — a silent rollback. $body")
                assertEquals(1L, aggregates, "the closing answered 201 but its Kassenbuch entry was not committed")
            } else {
                assertTrue(status.value >= 400, "unexpected status $status")
                assertEquals(0L, zBons, "a failed closing must not leave a Z-Bon behind")
                assertEquals(0L, aggregates, "a failed closing must not leave its Kassenbuch entry behind")
            }
        }

        /** A best-effort step failed: the closing must still be committed, and the failure logged. */
        fun requireCommittedBestEffortFailureLogged(step: String) {
            requireConsistent()
            assertEquals(HttpStatusCode.Created, status, "a best-effort $step failure must not fail the closing: $body")
            assertTrue(
                logged.any { it.level.isGreaterOrEqual(Level.WARN) && it.formattedMessage.contains(step, ignoreCase = true) },
                "the $step failure must be logged; got ${logged.map { it.formattedMessage }}",
            )
        }
    }

    private fun closeTheDay(
        override: Module,
        routeTakingsToSafe: Boolean = false,
    ): ClosingOutcome {
        lateinit var fixture: SeededTippedDay
        val logger = LoggerFactory.getLogger(ZBonServiceImpl::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        lateinit var outcome: ClosingOutcome
        try {
            testDbApp(
                setupData = { db ->
                    fixture = SeededTippedDay(db.seed, "silent-rollback-till", "SRB")
                    fixture.seed(day)
                    if (routeTakingsToSafe) fixture.routeTakingsToSafe()
                },
                overrides = listOf(override),
            ) { client, db ->
                try {
                    val response = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())
                    outcome =
                        ClosingOutcome(
                            status = response.status,
                            body = response.bodyAsText(),
                            zBons = db.sql.long("SELECT count(*) FROM zbon"),
                            aggregates = db.sql.long("SELECT count(*) FROM kassenbuch_header WHERE is_zbon_aggregate = TRUE"),
                            logged = appender.list.toList(),
                        )
                } finally {
                    if (routeTakingsToSafe) fixture.stopRoutingToSafe()
                }
            }
        } finally {
            logger.detachAppender(appender)
            BillNumberTracker.clearAll()
        }
        assertFalse(outcome.body.isEmpty() && outcome.status == HttpStatusCode.Created, "empty 201 body")
        return outcome
    }

    /** The cancel path never signs; any call is a test bug. */
    private object UnusedTse : TseSignProvider {
        override suspend fun quickSign(
            processType: String,
            processData: String,
            clientId: String,
        ) = throw UnsupportedOperationException()

        override suspend fun startTransaction(
            processType: String,
            clientId: String,
        ) = throw UnsupportedOperationException()

        override suspend fun updateTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
        ) = throw UnsupportedOperationException()

        override suspend fun finishTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
            processType: String,
        ) = throw UnsupportedOperationException()

        override suspend fun checkHealth() = null

        override fun isConnected(): Boolean = false

        override fun getCachedMode(): String = "SIMULATION"

        override fun registerConnectionListener() = Unit

        override suspend fun restartConnection() = null

        override fun close() = Unit
    }
}
