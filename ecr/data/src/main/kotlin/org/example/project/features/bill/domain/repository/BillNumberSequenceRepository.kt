package org.example.project.features.bill.domain.repository

/**
 * The Kassenbeleg counter (`bill_number_sequence`, one row per month, `period` = `yyMM`) and the bill numbers it must
 * start past. Never opens a transaction: `BillNumberAllocator` owns the seed's, and an issuance runs on the bill's.
 */
interface BillNumberSequenceRepository {
    /** The month's `next_value`, or null before the month is seeded. */
    fun find(period: String): Long?

    /** Creates the row of [period] at [nextValue]; a second insert for one period fails on `bill_number_sequence_period_unique`. */
    fun insert(
        period: String,
        nextValue: Long,
    )

    /** Adds one to the counter of [period], taking its row lock to the end of the transaction; false when there is no row. */
    fun increment(period: String): Boolean

    /** The highest N among the issued bill numbers starting with [prefix] (`RE-yyMM`), null when there is none. */
    fun highestIssued(prefix: String): Long?
}
