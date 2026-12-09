package org.example.project.features.order.data.service

import org.example.project.core.locks.EcrLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.order.domain.repository.OrderNumberSequenceRepository
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Issues order numbers, `ORD-yyyyMMdd-N`, from the single `order_number_sequence` row (`prefix = 'ORD'`). N is one
 * global counter, not reset per day; the date is [today]'s.
 *
 * [ensureSeeded] creates the row, in its own READ COMMITTED transaction, before every order transaction opens
 * (`OrderService.prepareSettings`).
 * [next] increments it on the order's own transaction: the `UPDATE` comes first and takes the row lock itself, so
 * no separate locking read precedes it, then the value is read back. Two issuances therefore serialise on the row
 * across transactions and processes, and an order that rolls back returns its number. On PostgreSQL under
 * REPEATABLE_READ a waiter whose snapshot predates the winner's commit fails with 40001, and the order's
 * `withRetryThrows` re-runs it with a fresh snapshot; SQLite
 * serialises its writers.
 *
 * Seeding happens outside the order's snapshot because two first-ever creators would otherwise meet in an
 * `INSERT … ON CONFLICT` under REPEATABLE_READ, which fails with a unique violation the retry does not retry.
 * Here they meet on [EcrLocks.ORDER_NUMBER_SEED] at READ COMMITTED, and the second re-reads the committed row.
 * The lock serialises them on PostgreSQL, and SQLite serialises its writers anyway. Were both to pass the re-read, the later
 * insert would fail on `order_number_sequence_prefix_unique`. [ensureSeeded] therefore catches that violation outside the seed's
 * transaction and re-checks the row: present means another seeder won, so the caller carries on seeded.
 * There is no memo: a dev reset (`BootSeeds.resetTables`) recreates the table empty, and the next order seeds
 * it again.
 */
class OrderNumberAllocator(
    private val sequence: OrderNumberSequenceRepository,
    private val engine: DatabaseEngine,
    private val today: () -> LocalDate = LocalDate::now,
) {
    /**
     * Creates the counter row when it is missing, at [firstValue]. Opens its own write transaction and must be called
     * with none open: `OrderService.prepareSettings` calls it before the order transaction, for `createOrder` and the
     * table-session voucher sale alike, and nothing calls it inside one.
     *
     * A unique violation on the prefix means a concurrent first seeder inserted the row first (the seed lock
     * [EcrLocks.ORDER_NUMBER_SEED] normally prevents it). It is caught here, after the seed's own transaction has
     * ended (rolled back), and never reaches the order: when a re-check finds the row, the counter is seeded; when it
     * does not, the violation is rethrown.
     */
    suspend fun ensureSeeded() {
        try {
            seedIfMissing()
        } catch (e: Exception) {
            if (!engine.errors.violates(e, PREFIX_KEY) || !isSeeded()) throw e
        }
    }

    private suspend fun seedIfMissing() {
        engine.transactor.run(write = true) {
            if (sequence.find(PREFIX) == null) {
                engine.writeLock.lock(EcrLocks.ORDER_NUMBER_SEED)
                if (sequence.find(PREFIX) == null) sequence.insert(PREFIX, firstValue())
            }
        }
    }

    private suspend fun isSeeded(): Boolean = engine.transactor.run { sequence.find(PREFIX) != null }

    /**
     * The next order number, drawn on the caller's write transaction and returned to the counter if it rolls back.
     * Throws [IllegalStateException] when [ensureSeeded] has not created the row.
     */
    fun next(): String {
        check(sequence.increment(PREFIX)) { "order_number_sequence not seeded" }
        val nextValue = checkNotNull(sequence.find(PREFIX)) { "order_number_sequence row vanished after its increment" }
        val issued = nextValue - 1
        return "$PREFIX-${today().format(DATE_FORMAT)}-$issued"
    }

    /**
     * Where the counter starts: one past the highest N already issued, never below one past the highest order id
     * (the value the former `max(id) + 1` gave the next order), so an install without a counter row continues
     * where its numbering stopped.
     */
    private fun firstValue(): Long = maxOf(sequence.highestIssued(PREFIX), sequence.maxOrderId()) + 1

    private companion object {
        const val PREFIX = "ORD"
        val PREFIX_KEY = UniqueKey("order_number_sequence", listOf("prefix"), "order_number_sequence_prefix_unique")
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    }
}
