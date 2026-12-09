package org.example.project.features.document

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import org.example.project.banking.model.BankStatementFormat
import org.example.project.banking.model.BankTransaction
import org.example.project.banking.model.CreditDebit
import org.example.project.features.document.data.service.ParsedStatementWriter
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.example.project.banking.model.BankStatement as ParsedBankStatement

/**
 * Bank-statement ingest serialises on `AccountingLocks.STATEMENT_INGEST` (advisory lock 4002).
 *
 * `StatementDuplicateMarker` reads the account's other statements and then marks the repeats: a
 * check-then-act. Two overlapping imports running at the same time would each miss the other's uncommitted
 * entries, and neither would mark the repeats. `ParsedStatementWriter.write` therefore takes the lock as
 * its first statement. Here a side connection holds lock 4002 while a January–March re-export is written
 * through the real writer over the engine: the write must wait, and once the lock is released it must
 * complete and mark the entries January already holds.
 *
 * A **Postgres** test on purpose: the advisory lock is a no-op on SQLite.
 *
 * RED without `writeLock.lock(AccountingLocks.STATEMENT_INGEST)` in `ParsedStatementWriter.write`: the
 * import completes while the lock is held elsewhere.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StatementIngestLockPostgresTest {
    private val ingestLockId = 4002
    private val iban = "DE02120300000000202051"

    private lateinit var db: TestDbScope
    private lateinit var admin: UUID
    private lateinit var statements: BankStatementRecordRepository
    private lateinit var writer: ParsedStatementWriter

    @BeforeAll
    fun startDatabase() {
        db = TestDbScope.open()
        statements = db.seed.repository()
        writer = ParsedStatementWriter(statements, db.engine.writeLock)
        db.seed.shop()
        admin = db.seed.admin().id
    }

    @AfterAll
    fun stopDatabase() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun `an import waits for the ingest lock and then marks the repeats it would have missed`() =
        runBlocking {
            val january = statement("2026-01-01", "2026-01-31", listOf(entry("50.00", "2026-01-10", "REF-1")))
            val januaryId = db.engine.transactor.run(write = true) { writer.write(january, sourceDocumentId = sourceDocument()) }

            val quarter =
                statement(
                    "2026-01-01",
                    "2026-03-31",
                    listOf(entry("50.00", "2026-01-10", "REF-1"), entry("75.00", "2026-02-05", "REF-2")),
                )
            val quarterDocument = sourceDocument()

            val sideConn = db.db.dataSource.connection
            sideConn.autoCommit = false
            sideConn
                .prepareStatement("SELECT pg_advisory_xact_lock($ingestLockId)")
                .executeQuery()
                .use { it.next() }

            val quarterId =
                try {
                    val import =
                        async(Dispatchers.IO) {
                            db.engine.transactor.run(write = true) { writer.write(quarter, sourceDocumentId = quarterDocument) }
                        }

                    delay(2_000)
                    assertFalse(
                        import.isCompleted,
                        "the import completed while advisory lock $ingestLockId was held elsewhere: ParsedStatementWriter " +
                            "does not take AccountingLocks.STATEMENT_INGEST before reading the account's statements",
                    )

                    sideConn.commit()
                    withTimeout(30_000) { import.await() }
                } finally {
                    if (!sideConn.isClosed) sideConn.close()
                }

            val januaryEntry =
                db.engine.transactor
                    .run { statements.transactionsOf(januaryId) }
                    .single()
            val (stored, entries) = db.engine.transactor.run { statements.findById(quarterId) to statements.transactionsOf(quarterId) }
            assertEquals(januaryId, assertNotNull(stored).overlappingStatementId)
            assertEquals(2, entries.size, "nothing may be dropped")
            assertEquals(januaryEntry.id, entries[0].duplicateOfTransactionId, "the repeated January entry must be marked")
            assertNull(entries[1].duplicateOfTransactionId, "the February entry is new")
        }

    private fun sourceDocument(): Long =
        db.seed
            .createDocument(
                filename = "Kontoauszug.xml",
                fileType = "BANK_STATEMENT",
                filePath = "/tmp/statement-${System.nanoTime()}.xml",
                fileSize = 2048L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = admin,
                contentHash = "hash-${System.nanoTime()}",
            ).id

    private fun entry(
        amount: String,
        day: String,
        ref: String,
    ) = BankTransaction(
        bookingDate = LocalDate.parse(day),
        valueDate = LocalDate.parse(day),
        amount = BigDecimal(amount),
        currency = "EUR",
        creditDebit = CreditDebit.CREDIT,
        accountServicerReference = ref,
        counterpartyName = "Kunde Schmidt",
        counterpartyIban = "DE89370400440532013000",
        remittanceUnstructured = "Rechnung 2026-0042",
    )

    private fun statement(
        from: String,
        to: String,
        entries: List<BankTransaction>,
    ) = ParsedBankStatement(
        format = BankStatementFormat.CAMT053,
        currency = "EUR",
        transactions = entries,
        accountIban = iban,
        accountNumber = iban.takeLast(10),
        statementDate = LocalDate.parse(to),
        periodStart = LocalDate.parse(from),
        periodEnd = LocalDate.parse(to),
        openingBalance = BigDecimal("1000.00"),
        closingBalance = BigDecimal("1050.00"),
    )
}
