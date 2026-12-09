package org.example.project.features.kassenbuch

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DbErrorKind
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.TableDump
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.races.RaceDatabase
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.Connection
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The duplicate document-link race of `KassenbuchServiceImpl.linkDocument` on a real PostgreSQL, with two real
 * connections (follow-up 17, slice 4 ruling 5). `KassenbuchDocumentLinkWriteTest` stages the lost race on one connection
 * with a stale guard read; here the loser really waits on the winner's uncommitted row in the unique index on
 * `kassenbuch_header.linked_document_id`, observed in `pg_locks`, never timed. On `TestDb` since step 5 S4o.
 *
 * The three-request interleave:
 * 1. the **winner** links the document to entry A on a side connection and holds its transaction open;
 * 2. the **loser** (the production service) links the same document to entry B: its guard reads no link (the
 *    winner has not committed), and its `UPDATE` waits on the winner's transaction in the unique index;
 * 3. the winner commits, the loser's `UPDATE` fails with a unique violation and its transaction rolls back;
 * 4. before the loser's confirming read, a **third request** unlinks the document from entry A and commits;
 * 5. the confirming read finds the document linked nowhere, so the service cannot explain the violation and
 *    rethrows it unchanged.
 *
 * This pins TODAY's outcome, not a desired one: the caller sees the raw unique violation, not a [PosException],
 * which `StatusPages` renders as a 500 (its `Throwable` arm), and the audit row records it as FAILED. Nothing is
 * linked at the end. When the behaviour is changed on purpose, this case changes with it.
 *
 * The case fails for the reason it names: it asserts the confirming read ran exactly once (so the third request ran
 * between the violation and the read), that the failure is the unique violation and no refusal, that nothing is linked,
 * and the audit reason. Without the third request's unlink the confirming read finds the winner's link and the service
 * refuses with a [PosException] instead (checked as the negative control of S4o).
 */
@Tag("testdb")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("The duplicate Kassenbuch document-link race (Postgres)")
class KassenbuchDocumentLinkRacePostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var races: RaceDatabase
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private var belegCounter = 0
    private var docCounter = 0

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        races = RaceDatabase(db.postgres)
        races.boundLockWaits()
        shop = db.seed.shop()
        employee = db.seed.admin()
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `a lost link whose winner unlinks before the confirming read surfaces the raw unique violation`() {
        val document = newDocument()
        val winnerEntry = newHeader()
        val loserEntry = newHeader()

        val confirmingReads = AtomicInteger()
        val serviceRecords =
            UnlinkingBeforeConfirmingRead(KassenbuchRecordRepositoryImpl(db.engine)) {
                confirmingReads.incrementAndGet()
                // The third request: the winner's entry gives the document up again, committed on its own connection.
                races.execute("UPDATE kassenbuch_header SET linked_document_id = NULL WHERE id = $winnerEntry")
            }
        val service = newService(serviceRecords)

        val thrown =
            runBlocking {
                races.connect().use { winner ->
                    winner.autoCommit = false
                    try {
                        winner.createStatement().use {
                            it.executeUpdate("UPDATE kassenbuch_header SET linked_document_id = $document WHERE id = $winnerEntry")
                        }
                        val winnerXid = races.xidOf(winner)

                        val loser =
                            async(Dispatchers.IO) {
                                runCatching { service.linkDocument(employee.id.toString(), DEVICE, loserEntry, document) }
                            }
                        awaitWaiter("the loser's link on the winner's index entry", "locktype = 'transactionid' AND transactionid = '$winnerXid'::xid") {
                            if (loser.isCompleted) fail("the loser ended instead of waiting on the winner: ${runBlocking { loser.await() }}")
                        }
                        winner.commit()
                        withTimeout(COMPLETES_WITHIN_MS) { loser.await() }.exceptionOrNull()
                    } finally {
                        if (!winner.isClosed && !winner.autoCommit) runCatching { winner.rollback() }
                    }
                }
            }

        assertEquals(1, confirmingReads.get(), "the service ran its confirming read once, after the third request")
        assertNotNull(thrown, "the loser's link must fail")
        assertTrue(thrown !is PosException, "today the loser gets no refusal of its own, but: $thrown")
        assertEquals(
            DbErrorKind.UNIQUE_VIOLATION,
            db.engine.errors.kindOf(thrown),
            "the raw unique violation of linked_document_id, which StatusPages renders as a 500: $thrown",
        )
        assertEquals(listOf<Long?>(null, null), linksOf(winnerEntry, loserEntry), "the third request unlinked A, the loser linked nothing")
        val audit = auditRows().last()
        assertTrue(audit.startsWith("LINK_CASH_BOOK_DOCUMENT|FAILED|"), "the loser's audit row records the failure: $audit")
        assertTrue("PosException" !in audit, "the audit reason is the database error, not a refusal: $audit")
    }

    // ── rig ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * [inner], except that every [headerLinkedTo] runs [beforeRead] first. Given to the service as its own records
     * only (the link guard reads through a separate repository), so the one call it sees is the confirming read.
     */
    private class UnlinkingBeforeConfirmingRead(
        private val inner: KassenbuchRecordRepository,
        private val beforeRead: () -> Unit,
    ) : KassenbuchRecordRepository by inner {
        override fun headerLinkedTo(documentId: Long): Long? {
            beforeRead()
            return inner.headerLinkedTo(documentId)
        }
    }

    /** As `KassenbuchDocumentLinkWriteTest` builds it: [serviceRecords] for the service's own reads, a plain repository for the link guard. */
    private fun newService(serviceRecords: KassenbuchRecordRepository): KassenbuchServiceImpl =
        db.seed.kassenbuchServiceOf(
            terminalRepository = failing(),
            records = serviceRecords,
            documents = db.seed.kassenbuchDocuments(pdfGenerationService = failing(), documentManagementService = failing()),
            configManager = failing(),
            links =
                KassenbuchDocumentLinks(
                    KassenbuchRecordRepositoryImpl(db.engine),
                    db.seed.kassenbuchDocuments(pdfGenerationService = failing(), documentManagementService = failing()),
                ),
            signer =
                db.seed.kassenbuchTseSigner(
                    failing(),
                    TseServiceFactory(
                        tseSignClient = failing(),
                        signer = db.seed.tseVorgangSigner(failing(), failing(), failing()),
                    ),
                    failing(),
                ),
        )

    /**
     * Polls `pg_locks` until exactly one transaction of this database waits, ungranted, on a lock matching [lock];
     * [check] runs each round. The poll is limited to `current_database()`.
     */
    private suspend fun awaitWaiter(
        who: String,
        lock: String,
        check: () -> Unit,
    ) {
        val sql =
            "SELECT count(*) FROM pg_locks WHERE NOT granted " +
                "AND (database IS NULL OR database = (SELECT oid FROM pg_database WHERE datname = current_database())) AND $lock"
        races.connect().use { observer: Connection ->
            var waiting = -1
            val reached =
                withTimeoutOrNull(WAITER_WITHIN_MS) {
                    while (true) {
                        check()
                        waiting = observer.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next().let { rs.getInt(1) } } }
                        if (waiting == 1) break
                        delay(POLL_MS)
                    }
                    true
                }
            assertTrue(reached == true, "$who: expected one transaction waiting, saw $waiting")
        }
    }

    private fun linksOf(vararg headerIds: Long): List<Long?> = headerIds.map { db.seed.header(it).linkedDocumentId }

    /** `<operation>|SUCCESS|<entity_id>`, or `<operation>|FAILED|<entity_id>|<reason>`, in id order. */
    private fun auditRows(): List<String> =
        TableDump(db.sql)
            .dump("transaction_audit_log", listOf("operation", "reason", "entity_id"), "id")
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }
            .map { line ->
                val (operation, reason, entityId) = line.split("|", limit = 3)
                if (reason == "Success") "$operation|SUCCESS|$entityId" else "$operation|FAILED|$entityId|$reason"
            }

    private fun newHeader(): Long =
        db.fiscalRows.kassenbuchHeader(
            shopId = shop.shopId,
            cashBookId = db.seed.fiscalBook(shop.shopId).id,
            employeeId = employee.id,
            entryType = KassenbuchEntryType.CASH_DEPOSIT,
            belegNr = "2026-04-%04d".format(++belegCounter),
            belegDatum = "13.04.2026",
            belegtext = "Einlage",
            waehrung = "EUR",
            totalAmount = BigDecimal("10.0000"),
            currentBalance = BigDecimal("10.0000"),
            tseSigningStatus = TseSigningStatus.SIGNED,
            linkedDocumentId = null,
            isLocked = false,
            createdAt = currentTimeStamp(),
        )

    private fun newDocument(): Long {
        val filename = "race-link-${++docCounter}.pdf"
        return ClosingDocuments(db.seed)
            .create(
                filename = filename,
                fileType = "INVOICE",
                filePath = "/tmp/test/$filename",
                fileSize = 1024L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = employee.id,
                contentHash = "hash-$filename",
                mediaType = "application/pdf",
            ).id
    }

    private inline fun <reified T : Any> failing(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Failing${T::class.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError("${T::class.simpleName}.${method.name} must not be called by a document-link write")
            }
        } as T

    private companion object {
        const val DEVICE = "test-device"

        const val WAITER_WITHIN_MS = 15_000L
        const val POLL_MS = 20L
        const val COMPLETES_WITHIN_MS = 30_000L
    }
}
