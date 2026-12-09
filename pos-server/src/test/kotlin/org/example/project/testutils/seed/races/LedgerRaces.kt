package org.example.project.testutils.seed.races

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.example.project.core.locks.FiscalLocks
import java.sql.Connection
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * `testutils.CashLedgerRaces` on [RaceDatabase] (step 5 S4o): side transactions holding `FiscalLocks.CASH_LEDGER`,
 * writers queued behind one, a writer held inside its locked region ([HoldingDocuments]), and waits observed in
 * `pg_locks`, never timed. Same behaviour and same bounds as the retired harness; only the connections differ (the
 * case's own database, unpooled, no Exposed).
 *
 * **Every wait is bounded.** Coroutine waits run under `withTimeout`. A writer blocked inside a JDBC call cannot be
 * cancelled, though, and a `coroutineScope` joins its children before it rethrows, so a failed assertion would
 * otherwise wait forever on a writer that is itself waiting on a lock the harness holds. Two rules prevent that: every
 * lock the harness holds is let go *inside* the scope, before the scope joins its children ([withSideLock] rolls back
 * in a `finally` inside its scope, and [HoldingDocuments]' holds time out); and [RaceDatabase.boundLockWaits] gives the
 * case's database a `lock_timeout`, so any lock wait of any session ends in an error after
 * [RaceDatabase.LOCK_TIMEOUT_MS] instead of blocking.
 */
class LedgerRaces(
    private val database: RaceDatabase,
    private val docs: HoldingDocuments? = null,
) {
    /** A new connection to the case's database as the superuser; the caller closes it. */
    fun connect(): Connection = database.connect()

    /**
     * Runs [block] while a side transaction on its own connection holds `pg_advisory_xact_lock(CASH_LEDGER)`.
     * `release` ends that transaction. If [block] fails, the side transaction is rolled back inside the scope, before
     * the scope joins the writers [block] started, so a writer still blocked on the lock gets it and ends.
     */
    suspend fun <T> withSideLock(block: suspend CoroutineScope.(release: () -> Unit) -> T): T {
        val side: Connection = connect()
        try {
            side.autoCommit = false
            side.prepareStatement("SELECT pg_advisory_xact_lock(${FiscalLocks.CASH_LEDGER.id})").use { it.executeQuery().use { rs -> rs.next() } }
            return coroutineScope {
                try {
                    block { side.commit() }
                } finally {
                    // Inside the scope: the lock must be gone before the scope joins the writers.
                    side.rollback()
                }
            }
        } finally {
            if (!side.isClosed) {
                side.rollback()
                side.close()
            }
        }
    }

    /**
     * Two writers queued behind a side transaction holding the lock: [a] starts and is seen waiting, then [b] starts
     * and both are seen waiting, then the lock is released. Postgres grants waiters in queue order, so [a] books first.
     */
    suspend fun queuedTogether(
        a: suspend () -> Any,
        b: suspend () -> Any,
    ): List<Result<Any>> =
        withSideLock { release ->
            val first = async(Dispatchers.IO) { runCatching { a() } }
            awaitWaiters(1, "the first queued writer", first)
            val second = async(Dispatchers.IO) { runCatching { b() } }
            awaitWaiters(2, "both queued writers", first, second)
            release()
            withTimeout(COMPLETES_WITHIN_MS) { listOf(first.await(), second.await()) }
        }

    /**
     * [first] runs until its next Eigenbeleg at [site] is held ([HoldingDocuments]); then [second] starts and must be
     * seen waiting on the lock [first] holds; then the hold is released and both are awaited. A hold outside [first]'s
     * locked region fails the waiter poll instead of passing silently.
     */
    suspend fun heldFirst(
        site: HoldingDocuments.Site,
        first: suspend () -> Any,
        second: suspend () -> Any,
    ): List<Result<Any>> =
        coroutineScope {
            val docs = requireNotNull(docs) { "heldFirst needs the HoldingDocuments of the case" }
            docs.isolations.clear()
            docs.lockViews.clear()
            val hold = docs.holdNext(site)
            val a = async(Dispatchers.IO) { runCatching { first() } }
            try {
                withTimeout(COMPLETES_WITHIN_MS) { hold.entered.await() }
                val b = async(Dispatchers.IO) { runCatching { second() } }
                awaitWaiters(1, "the second writer, while the first is held", a, b)
                hold.release.complete(Unit)
                withTimeout(COMPLETES_WITHIN_MS) { listOf(a.await(), b.await()) }
            } finally {
                hold.release.complete(Unit)
                docs.clearHold()
            }
        }

    /**
     * Polls `pg_locks` on an observer connection of this case's database until exactly [n] transactions wait,
     * ungranted, on advisory key `FiscalLocks.CASH_LEDGER.id`. Fails, naming [who], when any of [calls] ends first or
     * the count is not reached within [WAITERS_WITHIN_MS].
     */
    suspend fun awaitWaiters(
        n: Int,
        who: String,
        vararg calls: Deferred<Result<Any>>,
    ) {
        val key = FiscalLocks.CASH_LEDGER.id
        awaitLockWaiters(
            n,
            "$who on CASH_LEDGER ($key)",
            "locktype = 'advisory' AND classid = ${key ushr 32} AND objid = ${key and 0xFFFFFFFFL} AND objsubid = 1",
            *calls,
        )
    }

    /**
     * Polls `pg_locks` until exactly [n] transactions of this case's database wait, ungranted, on a lock matching the
     * SQL predicate [lock] (for example `locktype = 'transactionid' AND transactionid = '123'::xid`). Fails, naming
     * [who], when any of [calls] ends first or the count is not reached within [WAITERS_WITHIN_MS].
     */
    suspend fun awaitLockWaiters(
        n: Int,
        who: String,
        lock: String,
        vararg calls: Deferred<Result<Any>>,
    ) {
        val sql =
            "SELECT count(*) FROM pg_locks WHERE NOT granted " +
                "AND (database IS NULL OR database = (SELECT oid FROM pg_database WHERE datname = current_database())) " +
                "AND $lock"
        connect().use { observer ->
            var waiting = -1
            val reached =
                withTimeoutOrNull(WAITERS_WITHIN_MS) {
                    while (true) {
                        calls.firstOrNull { it.isCompleted }?.let {
                            fail("$who: a writer ended instead of waiting: ${it.await()}")
                        }
                        waiting = observer.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next().let { rs.getInt(1) } } }
                        if (waiting == n) break
                        delay(POLL_MS)
                    }
                    true
                }
            assertTrue(reached == true, "$who: expected $n transaction(s) waiting, saw $waiting — the lock is not taken first")
        }
    }

    companion object {
        /** How long [awaitWaiters] waits for the expected waiters. */
        const val WAITERS_WITHIN_MS = 15_000L

        /** How often [awaitWaiters] reads `pg_locks`. */
        const val POLL_MS = 20L

        /** Generous: a released writer finishes in well under a second on an idle machine. */
        const val COMPLETES_WITHIN_MS = 30_000L
    }
}
