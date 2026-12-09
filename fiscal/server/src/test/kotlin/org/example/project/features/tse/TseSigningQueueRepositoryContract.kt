package org.example.project.features.tse

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.tse.data.repository.TseSigningQueueRepositoryImpl
import org.example.project.features.tse.domain.models.NewTseSigningQueueEntry
import org.example.project.features.tse.domain.repository.TseSigningQueueRepository
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TseSigningQueueRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with
 * the fiscal schema per test through [newEngine]. Fixture rows are inserted with raw SQL or through the repository;
 * every call runs inside the engine's own transaction, as the queue service runs it. Times are relative to the shop
 * clock ([currentTimeStamp]), the clock the repository stamps and filters with.
 */
abstract class TseSigningQueueRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): TseSigningQueueRepository = TseSigningQueueRepositoryImpl(engine)

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TseSigningQueueRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun String?.literal(): String = if (this == null) "NULL" else "'$this'"

    private fun LocalDateTime?.literal(): String = this?.let { LocalDateTimeTextAdapter.encode(it) }.literal()

    private fun LocalDateTime.shifted(
        amount: Long,
        unit: DateTimeUnit.TimeBased,
    ): LocalDateTime =
        toInstant(TimeZone.currentSystemDefault())
            .plus(amount, unit)
            .toLocalDateTime(TimeZone.currentSystemDefault())

    private fun minutesAgo(minutes: Long) = currentTimeStamp().shifted(-minutes, DateTimeUnit.MINUTE)

    /** [value] at the microsecond precision every engine stores. */
    private fun micro(value: LocalDateTime) = LocalDateTimeTextAdapter.decode(LocalDateTimeTextAdapter.encode(value))

    @Suppress("LongParameterList") // a fixture row names the columns a case varies
    private fun row(
        id: Long,
        referenceId: String = "ref-$id",
        entityType: TseEntityType = TseEntityType.BILL,
        status: TseSigningStatus = TseSigningStatus.PENDING,
        createdAt: LocalDateTime = minutesAgo(60),
        nextRetryAt: LocalDateTime? = null,
        lastAttemptAt: LocalDateTime? = null,
        retryCount: Int = 0,
        lastError: String? = null,
        lastErrorCode: String? = null,
    ) = execute(
        "INSERT INTO tse_signing_queue (id, reference_id, entity_type, process_type, process_data, client_id, " +
            "signing_status, retry_count, max_retries, last_error, last_error_code, created_at, last_attempt_at, " +
            "next_retry_at, priority) VALUES ($id, '$referenceId', '${entityType.name}', 'Kassenbeleg-V1', 'data-$id', " +
            "'TERM-1', '${status.name}', $retryCount, 10, ${lastError.literal()}, ${lastErrorCode.literal()}, " +
            "${createdAt.literal()}, ${lastAttemptAt.literal()}, ${nextRetryAt.literal()}, 5)",
    )

    private fun ready(ignoreBackoff: Boolean = false) = inTransaction { repository.findReadyForProcessing(50, ignoreBackoff) }.map { it.id }

    @Test
    fun `create stores PENDING, retry 0 of 10, created now`() {
        val before = micro(currentTimeStamp())
        val created =
            inTransaction {
                repository.create(
                    NewTseSigningQueueEntry(
                        referenceId = "79",
                        entityType = TseEntityType.ORDER,
                        processType = "Bestellung-V1",
                        processData = "1;\"Pils\";4.50",
                        clientId = "TERM-7",
                        priority = 3,
                        openTseTransactionNumber = 41,
                    ),
                )
            }
        val after = currentTimeStamp()

        val stored = assertNotNull(inTransaction { repository.findById(created.id) })
        assertEquals("79", stored.referenceId)
        assertEquals(TseEntityType.ORDER, stored.entityType)
        assertEquals("Bestellung-V1", stored.processType)
        assertEquals("1;\"Pils\";4.50", stored.processData)
        assertEquals("TERM-7", stored.clientId)
        assertEquals(3, stored.priority)
        assertEquals(41L, stored.openTseTransactionNumber)
        assertEquals(TseSigningStatus.PENDING, stored.signingStatus)
        assertEquals(0, stored.retryCount)
        assertEquals(10, stored.maxRetries)
        assertNull(stored.lastError)
        assertNull(stored.lastErrorCode)
        assertNull(stored.lastAttemptAt)
        assertNull(stored.signedAt)
        assertNull(stored.nextRetryAt)
        assertNull(stored.tseTransactionId)
        assertTrue(stored.createdAt in before..after, "created ${stored.createdAt}, expected between $before and $after")
        assertEquals(stored.copy(createdAt = micro(created.createdAt)), created.copy(createdAt = micro(created.createdAt)))
    }

    @Test
    fun `findByReference returns the newest open row of that Vorgang`() {
        row(3, referenceId = "79", status = TseSigningStatus.QUEUED)
        row(5, referenceId = "79", status = TseSigningStatus.PENDING)
        row(9, referenceId = "79", status = TseSigningStatus.SIGNED)
        row(11, referenceId = "79", status = TseSigningStatus.CANCELLED)
        row(1, referenceId = "79", entityType = TseEntityType.ORDER)
        // Rewriting a row moves it on a heap; the answer must still be by id.
        execute("UPDATE tse_signing_queue SET last_error = 'moved' WHERE id = 3")

        assertEquals(5L, inTransaction { repository.findByReference("79", TseEntityType.BILL) }?.id)
        assertNull(inTransaction { repository.findByReference("80", TseEntityType.BILL) })
    }

    @Test
    fun `findByReference counts FAILED as open, and falls back to the newest row when none is open`() {
        row(2, referenceId = "79", status = TseSigningStatus.PROCESSING)
        row(4, referenceId = "79", status = TseSigningStatus.FAILED)
        row(6, referenceId = "79", status = TseSigningStatus.SIGNED)
        row(1, referenceId = "80", status = TseSigningStatus.SIGNED)
        row(7, referenceId = "80", status = TseSigningStatus.CANCELLED)
        row(3, referenceId = "80", status = TseSigningStatus.SIGNED)

        assertEquals(4L, inTransaction { repository.findByReference("79", TseEntityType.BILL) }?.id)
        assertEquals(7L, inTransaction { repository.findByReference("80", TseEntityType.BILL) }?.id)
    }

    @Test
    fun `findActiveByReference skips a newer FAILED row and finished rows`() {
        row(2, referenceId = "79", status = TseSigningStatus.QUEUED)
        row(4, referenceId = "79", status = TseSigningStatus.FAILED)
        row(6, referenceId = "79", status = TseSigningStatus.SIGNED)
        row(3, referenceId = "80", status = TseSigningStatus.PENDING)
        row(5, referenceId = "80", status = TseSigningStatus.PROCESSING)
        row(1, referenceId = "81", status = TseSigningStatus.FAILED)
        row(7, referenceId = "81", status = TseSigningStatus.CANCELLED)

        assertEquals(2L, inTransaction { repository.findActiveByReference("79", TseEntityType.BILL) }?.id)
        assertEquals(5L, inTransaction { repository.findActiveByReference("80", TseEntityType.BILL) }?.id)
        assertNull(inTransaction { repository.findActiveByReference("81", TseEntityType.BILL) })
        assertNull(inTransaction { repository.findActiveByReference("79", TseEntityType.ORDER) })
    }

    @Test
    fun `existsForReference sees any status`() {
        row(1, referenceId = "79", status = TseSigningStatus.CANCELLED)

        assertTrue(inTransaction { repository.existsForReference("79", TseEntityType.BILL) })
        assertFalse(inTransaction { repository.existsForReference("79", TseEntityType.ORDER) })
        assertFalse(inTransaction { repository.existsForReference("80", TseEntityType.BILL) })
    }

    @Test
    fun `ready entries come oldest first by created_at then id, sub-second included`() {
        val base = minutesAgo(60)
        val t0 = LocalDateTime(base.year, base.month, base.day, base.hour, base.minute, base.second, 100_000_000)
        row(1, createdAt = t0.shifted(700, DateTimeUnit.MILLISECOND))
        row(2, createdAt = t0)
        row(3, createdAt = t0.shifted(300, DateTimeUnit.MILLISECOND))
        row(4, createdAt = t0, status = TseSigningStatus.QUEUED)
        row(5, status = TseSigningStatus.SIGNED, createdAt = t0.shifted(-10, DateTimeUnit.MINUTE))

        assertEquals(listOf(2L, 4L, 3L, 1L), ready())
        assertEquals(listOf(2L, 4L), inTransaction { repository.findReadyForProcessing(2) }.map { it.id })
    }

    @Test
    fun `ready entries skip a future retry unless backoff is ignored`() {
        row(1, status = TseSigningStatus.QUEUED, nextRetryAt = currentTimeStamp().shifted(1, DateTimeUnit.HOUR), createdAt = minutesAgo(30))
        row(2, status = TseSigningStatus.QUEUED, nextRetryAt = minutesAgo(1), createdAt = minutesAgo(20))
        row(3, status = TseSigningStatus.PENDING, createdAt = minutesAgo(10))

        assertEquals(listOf(2L, 3L), ready())
        assertEquals(listOf(1L, 2L, 3L), ready(ignoreBackoff = true))
    }

    @Test
    fun `an unexpired PROCESSING lease is never ready, an expired one is`() {
        row(1, status = TseSigningStatus.PROCESSING, lastAttemptAt = minutesAgo(1), createdAt = minutesAgo(50))
        row(2, status = TseSigningStatus.PROCESSING, lastAttemptAt = minutesAgo(20), createdAt = minutesAgo(40))
        row(3, status = TseSigningStatus.PROCESSING, lastAttemptAt = null, createdAt = minutesAgo(30))
        row(4, status = TseSigningStatus.FAILED, createdAt = minutesAgo(20))
        row(5, status = TseSigningStatus.CANCELLED, createdAt = minutesAgo(10))

        assertEquals(listOf(2L, 3L), ready())
        assertEquals(listOf(2L, 3L), ready(ignoreBackoff = true))
    }

    @Test
    fun `findOldestAwaitingSigning takes PENDING or QUEUED, oldest`() {
        assertNull(inTransaction { repository.findOldestAwaitingSigning() })
        row(1, status = TseSigningStatus.SIGNED, createdAt = minutesAgo(90))
        row(2, status = TseSigningStatus.PROCESSING, createdAt = minutesAgo(80))
        row(3, status = TseSigningStatus.PENDING, createdAt = minutesAgo(10))
        row(4, status = TseSigningStatus.QUEUED, createdAt = minutesAgo(30), nextRetryAt = currentTimeStamp().shifted(1, DateTimeUnit.HOUR))

        assertEquals(4L, inTransaction { repository.findOldestAwaitingSigning() }?.id)
    }

    @Test
    fun `findByStatus and findByEntityType page newest first`() {
        row(1, status = TseSigningStatus.FAILED, createdAt = minutesAgo(30))
        row(2, status = TseSigningStatus.FAILED, createdAt = minutesAgo(10), entityType = TseEntityType.ORDER)
        row(3, status = TseSigningStatus.FAILED, createdAt = minutesAgo(20))
        row(4, status = TseSigningStatus.PENDING, createdAt = minutesAgo(5))

        assertEquals(listOf(2L, 3L), inTransaction { repository.findByStatus(TseSigningStatus.FAILED, 2, 0) }.map { it.id })
        assertEquals(listOf(1L), inTransaction { repository.findByStatus(TseSigningStatus.FAILED, 2, 2) }.map { it.id })
        assertEquals(listOf(4L, 3L), inTransaction { repository.findByEntityType(TseEntityType.BILL, 2, 0) }.map { it.id })
        assertEquals(listOf(1L), inTransaction { repository.findByEntityType(TseEntityType.BILL, 2, 2) }.map { it.id })
    }

    @Test
    fun `updateStatus with a null error keeps the stored error`() {
        row(1, status = TseSigningStatus.FAILED, lastError = "boom", lastErrorCode = "TSE_UNREACHABLE", retryCount = 4)

        val kept = assertNotNull(inTransaction { repository.updateStatus(1, TseSigningStatus.PENDING) })
        assertEquals(TseSigningStatus.PENDING, kept.signingStatus)
        assertEquals("boom", kept.lastError)
        assertEquals("TSE_UNREACHABLE", kept.lastErrorCode)
        assertEquals(4, kept.retryCount)

        val replaced = assertNotNull(inTransaction { repository.updateStatus(1, TseSigningStatus.QUEUED, "later", "X") })
        assertEquals("later", replaced.lastError)
        assertEquals("X", replaced.lastErrorCode)
        assertEquals(replaced, inTransaction { repository.findById(1) })
    }

    @Test
    fun `markAsProcessing stamps the attempt now`() {
        row(1, status = TseSigningStatus.QUEUED, lastError = "boom")
        val before = micro(currentTimeStamp())

        val claimed = assertNotNull(inTransaction { repository.markAsProcessing(1) })
        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(TseSigningStatus.PROCESSING, stored.signingStatus)
        assertEquals("boom", stored.lastError)
        val attempt = assertNotNull(stored.lastAttemptAt)
        assertTrue(attempt in before..currentTimeStamp())
        assertTrue(assertNotNull(claimed.lastAttemptAt) >= before)
        assertEquals(stored.copy(lastAttemptAt = null), claimed.copy(lastAttemptAt = null))
    }

    @Test
    fun `markForRetry increments the retry count and sets the next retry`() {
        row(1, status = TseSigningStatus.PROCESSING, retryCount = 2)
        val next = LocalDateTime(2030, 1, 2, 3, 4, 5, 678_901_000)

        inTransaction { repository.markForRetry(1, "lost", "TSE_COMMUNICATION_TIMEOUT", next) }
        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(TseSigningStatus.QUEUED, stored.signingStatus)
        assertEquals(3, stored.retryCount)
        assertEquals("lost", stored.lastError)
        assertEquals("TSE_COMMUNICATION_TIMEOUT", stored.lastErrorCode)
        assertEquals(next, stored.nextRetryAt)
    }

    @Test
    fun `markForRetryUncounted keeps the retry count and sets the next retry`() {
        row(1, status = TseSigningStatus.PROCESSING, retryCount = 2, lastError = "old", lastErrorCode = "OLD")
        val next = LocalDateTime(2030, 1, 2, 3, 4, 5, 678_901_000)

        val returned = inTransaction { repository.markForRetryUncounted(1, "refused", "TSE_CONNECTION_FAILED", next) }
        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(stored, returned)
        assertEquals(TseSigningStatus.QUEUED, stored.signingStatus)
        assertEquals(2, stored.retryCount)
        assertEquals("refused", stored.lastError)
        assertEquals("TSE_CONNECTION_FAILED", stored.lastErrorCode)
        assertEquals(next, stored.nextRetryAt)
    }

    @Test
    fun `markAsFailed counts the last attempt`() {
        row(1, status = TseSigningStatus.PROCESSING, retryCount = 9)

        inTransaction { repository.markAsFailed(1, "gone", null) }
        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(TseSigningStatus.FAILED, stored.signingStatus)
        assertEquals(10, stored.retryCount)
        assertEquals("gone", stored.lastError)
        assertNull(stored.lastErrorCode)
    }

    @Test
    fun `allowOneMoreAttempt raises the maximum only for an entry whose attempts are used up`() {
        row(1, status = TseSigningStatus.FAILED, retryCount = 10)
        row(2, status = TseSigningStatus.QUEUED, retryCount = 3)

        assertTrue(inTransaction { repository.allowOneMoreAttempt(1) })
        assertFalse(inTransaction { repository.allowOneMoreAttempt(2) })
        assertFalse(inTransaction { repository.allowOneMoreAttempt(99) })
        val raised = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(10 to 11, raised.retryCount to raised.maxRetries)
        assertEquals(TseSigningStatus.FAILED, raised.signingStatus)
        assertEquals(10, assertNotNull(inTransaction { repository.findById(2) }).maxRetries)
    }

    @Test
    fun `markAsSigned clears the error and links the transaction`() {
        execute("INSERT INTO tse_transaction (id, tse_mode, \"state\") VALUES (7, 'NORMAL', 'FINISHED')")
        row(1, status = TseSigningStatus.PROCESSING, lastError = "lost", lastErrorCode = "X", retryCount = 1)
        val before = micro(currentTimeStamp())

        inTransaction { repository.markAsSigned(1, 7) }
        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(TseSigningStatus.SIGNED, stored.signingStatus)
        assertEquals(7L, stored.tseTransactionId)
        assertNull(stored.lastError)
        assertNull(stored.lastErrorCode)
        assertEquals(1, stored.retryCount)
        assertTrue(assertNotNull(stored.signedAt) in before..currentTimeStamp())
    }

    @Test
    fun `cancel sets CANCELLED and nothing else`() {
        row(1, status = TseSigningStatus.QUEUED, lastError = "lost", retryCount = 2)

        inTransaction { repository.cancel(1) }
        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(TseSigningStatus.CANCELLED, stored.signingStatus)
        assertEquals("lost", stored.lastError)
        assertEquals(2, stored.retryCount)
    }

    /**
     * Follow-up 3: every mark is one UPDATE of the columns it owns. A column it does not own keeps what another writer
     * put there, here written behind the repository's back between the marks, as a concurrent worker would.
     */
    @Test
    fun `every mark leaves the columns it does not own`() {
        execute("INSERT INTO tse_transaction (id, tse_mode, \"state\") VALUES (7, 'NORMAL', 'FINISHED')")
        val attempt = micro(minutesAgo(30))
        val retry = micro(minutesAgo(-30))
        row(1, status = TseSigningStatus.PROCESSING, retryCount = 3, lastAttemptAt = attempt, nextRetryAt = retry)
        execute("UPDATE tse_signing_queue SET tse_transaction_id = 7 WHERE id = 1")

        inTransaction { repository.updateStatus(1, TseSigningStatus.PENDING) }
        inTransaction { repository.cancel(1) }
        inTransaction { repository.markForRetryUncounted(1, "refused", "X", retry) }
        val afterStatusMarks = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(3, afterStatusMarks.retryCount)
        assertEquals(7L, afterStatusMarks.tseTransactionId)
        assertEquals(attempt, afterStatusMarks.lastAttemptAt)
        assertNull(afterStatusMarks.signedAt)

        execute("UPDATE tse_signing_queue SET retry_count = 5 WHERE id = 1")
        inTransaction { repository.markAsProcessing(1) }
        inTransaction { repository.markForRetry(1, "lost", "TSE_COMMUNICATION_TIMEOUT", retry) }
        val afterCounted = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(6, afterCounted.retryCount, "counted on the stored value, not on one read before")
        assertEquals(7L, afterCounted.tseTransactionId)

        execute("UPDATE tse_signing_queue SET retry_count = 8 WHERE id = 1")
        inTransaction { repository.markAsFailed(1, "gone", "Y") }
        val failed = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(9, failed.retryCount)
        assertEquals(7L, failed.tseTransactionId)
        assertEquals(retry, failed.nextRetryAt)
    }

    @Test
    fun `getStatusCounts names every status, zero when absent`() {
        row(1, status = TseSigningStatus.PENDING)
        row(2, status = TseSigningStatus.PENDING)
        row(3, status = TseSigningStatus.FAILED)

        val counts = inTransaction { repository.getStatusCounts() }
        assertEquals(TseSigningStatus.entries.toSet(), counts.keys)
        assertEquals(2L, counts[TseSigningStatus.PENDING])
        assertEquals(1L, counts[TseSigningStatus.FAILED])
        assertEquals(0L, counts[TseSigningStatus.SIGNED])
        assertEquals(0L, counts[TseSigningStatus.NOT_APPLICABLE])
    }

    @Test
    fun `deleteOldEntries removes only old settled rows and keeps a never-signed FAILED one`() {
        val cutoff = minutesAgo(60 * 24)
        val old = cutoff.shifted(-1, DateTimeUnit.HOUR)
        row(1, status = TseSigningStatus.SIGNED, createdAt = old)
        row(2, status = TseSigningStatus.FAILED, createdAt = old)
        row(3, status = TseSigningStatus.CANCELLED, createdAt = old)
        row(4, status = TseSigningStatus.PENDING, createdAt = old)
        row(5, status = TseSigningStatus.QUEUED, createdAt = old)
        row(6, status = TseSigningStatus.SIGNED, createdAt = minutesAgo(5))

        assertEquals(2, inTransaction { repository.deleteOldEntries(cutoff) })
        assertEquals(listOf(2L, 4L, 5L, 6L), (1L..6L).filter { inTransaction { repository.findById(it) } != null })
        assertEquals(0, inTransaction { repository.deleteOldEntries(cutoff, listOf(TseSigningStatus.SIGNED)) })
    }

    @Test
    fun `an unknown id returns null from every mark`() {
        execute("INSERT INTO tse_transaction (id, tse_mode, \"state\") VALUES (7, 'NORMAL', 'FINISHED')")

        inTransaction {
            assertNull(repository.findById(99))
            assertNull(repository.updateStatus(99, TseSigningStatus.PENDING))
            assertNull(repository.markAsProcessing(99))
            assertNull(repository.markAsSigned(99, 7))
            assertNull(repository.markForRetry(99, "e", null, LocalDateTime(2030, 1, 1, 0, 0)))
            assertNull(repository.markForRetryUncounted(99, "e", null, LocalDateTime(2030, 1, 1, 0, 0)))
            assertNull(repository.markAsFailed(99, "e", null))
            assertNull(repository.cancel(99))
        }
    }
}
