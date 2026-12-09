package org.example.project.features.bill.data.service

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDate
import org.example.project.core.locks.EcrLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.bill.BILL_NUMBER_PREFIX
import org.example.project.features.bill.domain.repository.BillNumberSequenceRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.time.format.DateTimeFormatter

/**
 * Issues Kassenbeleg numbers, `RE-yyMMdd-N`, with N counted per month from that month's `bill_number_sequence` row
 * (`period` = `yyMM`). The date and the month come from [now] (the shop's time zone, the clock that stamps
 * `bill.end_time`), read once per issuance so the number's date and its month cannot disagree.
 *
 * [next] increments the month's row on the bill's own transaction: the `UPDATE` comes first and takes the row lock
 * itself, so no separate locking read precedes it, then the value is read back. Two issuances therefore serialise on
 * the row across transactions and processes, and a bill that rolls back returns its number, so the month's sequence
 * stays unique and gapless. On PostgreSQL under REPEATABLE_READ a waiter whose snapshot predates the winner's commit
 * fails with 40001, and `BillWriteConflict.retrying` re-runs it with a fresh snapshot; SQLite serialises its writers.
 *
 * [ensureSeeded] creates the month's row in its own READ COMMITTED transaction, before the bill's opens, so two
 * first-of-month bills meet on [EcrLocks.BILL_NUMBER_SEED] at READ COMMITTED and the second re-reads the committed
 * row, instead of colliding inside their snapshots. Were both to pass the re-read, the later insert would fail on
 * `bill_number_sequence_period_unique`; [ensureSeeded] catches that violation outside the seed's transaction and
 * re-checks the row.
 *
 * [next] seeds inline when the month's row is missing: a bill whose transaction crosses the month boundary after
 * [ensureSeeded], and a caller that never seeds first (accounting's clearing bill, through
 * `BillRepository.generatedBillNumber`). The inline seed takes the same lock and re-check on the caller's transaction;
 * a collision there is a unique violation on `bill_number_sequence_period_unique`, which `BillWriteConflict` maps to
 * 409 `BILL_NUMBER_COLLISION`.
 *
 * Lock order on the caller's transaction: whatever locks it already holds (on `createBill`: `r_table`, then
 * `table_session`; accounting's clearing bill: no row lock, but `AccountingLocks.ALLOCATION_LEDGER` (4004), taken as
 * the first statement of its transaction), then the month row (the [next] `UPDATE`). On an inline seed the month row
 * does not exist yet, so the failed `UPDATE` locks nothing: [EcrLocks.BILL_NUMBER_SEED] comes last, after those
 * locks, and the month row is created and locked by its increment under it.
 */
class BillNumberAllocator(
    private val sequence: BillNumberSequenceRepository,
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) {
    /**
     * Creates the current month's row when it is missing. Opens its own write transaction and must be called with none
     * open.
     *
     * A unique violation on the period means a concurrent first seeder inserted the row first (the seed lock
     * [EcrLocks.BILL_NUMBER_SEED] normally prevents it). It is caught here, after the seed's own transaction has ended
     * (rolled back): when a re-check finds the row, the month is seeded; when it does not, the violation is rethrown.
     */
    suspend fun ensureSeeded() {
        val period = periodOf(now())
        try {
            engine.transactor.run(write = true) { seedIfMissing(period) }
        } catch (e: Exception) {
            if (!engine.errors.violates(e, PERIOD_KEY) || !isSeeded(period)) throw e
        }
    }

    private suspend fun isSeeded(period: String): Boolean = engine.transactor.run { sequence.find(period) != null }

    /**
     * The next bill number, drawn on the caller's write transaction and returned to the counter if it rolls back. When
     * the month's row is missing it is seeded inline first, on the same transaction (see the class KDoc).
     */
    fun next(): String {
        val date = now().date.toJavaLocalDate().format(DATE_FORMAT)
        val period = date.substring(0, PERIOD_LENGTH)
        if (!sequence.increment(period)) {
            seedIfMissing(period)
            check(sequence.increment(period)) { "bill_number_sequence row for $period missing after its seed" }
        }
        val nextValue = checkNotNull(sequence.find(period)) { "bill_number_sequence row for $period vanished after its increment" }
        val issued = nextValue - 1
        return "$BILL_NUMBER_PREFIX-$date-$issued"
    }

    /** Creates the row of [period] when it is missing, under [EcrLocks.BILL_NUMBER_SEED], on the caller's transaction. */
    private fun seedIfMissing(period: String) {
        if (sequence.find(period) != null) return
        engine.writeLock.lock(EcrLocks.BILL_NUMBER_SEED)
        if (sequence.find(period) == null) sequence.insert(period, firstValue(period))
    }

    /**
     * Where a month's counter starts: one past the highest N already issued in that month, or 0 for a month without
     * bills — the value the old `count(*)` gave a month's first bill, so an install upgraded mid-month continues its
     * sequence and a fresh month's format is unchanged.
     */
    private fun firstValue(period: String): Long = sequence.highestIssued("$BILL_NUMBER_PREFIX-$period")?.plus(1) ?: 0L

    private fun periodOf(time: LocalDateTime): String =
        time.date
            .toJavaLocalDate()
            .format(DATE_FORMAT)
            .substring(0, PERIOD_LENGTH)

    private companion object {
        val PERIOD_KEY = UniqueKey("bill_number_sequence", listOf("period"), "bill_number_sequence_period_unique")
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMdd")

        /** `yyMM`, the leading part of [DATE_FORMAT]. */
        const val PERIOD_LENGTH = 4
    }
}
