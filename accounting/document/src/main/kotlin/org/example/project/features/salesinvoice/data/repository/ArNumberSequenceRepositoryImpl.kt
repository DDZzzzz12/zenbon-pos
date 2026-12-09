package org.example.project.features.salesinvoice.data.repository

import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.salesinvoice.domain.repository.ArNumberSequenceRepository

/** The one (prefix, year) counter row; a violation means two first issuances of a year both inserted it. */
val AR_NUMBER_SEQUENCE_KEY = UniqueKey("ar_number_sequence", listOf("prefix", "year"), "ar_number_sequence_prefix_year_unique")

/** A §14 number on two invoices; the last line of defence behind the counter. */
val SALES_INVOICE_NUMBER_KEY = UniqueKey("sales_invoice", listOf("invoice_number"), "sales_invoice_invoice_number_unique")

/**
 * [ArNumberSequenceRepository] on any [DatabaseEngine] (SQLite or PostgreSQL) through the shared queries
 * (`ArNumber.sq`), on the caller's write transaction. Never opens one.
 *
 * **Increment first.** The `UPDATE` comes before any read and takes the counter row's lock itself (the lock `SELECT … FOR UPDATE`
 * used to take), so two concurrent issuances serialise on the row across
 * transactions and processes and cannot read the same value; the issued number is the value read back minus one.
 * SQLite serialises all writers (`BEGIN IMMEDIATE`).
 *
 * **A year's first issuance seeds the row** when the increment changed nothing: it takes
 * [AccountingLocks.AR_NUMBER_SEED], increments again (a concurrent seeder that committed while it waited is visible
 * under READ COMMITTED, the issuing transaction's isolation) and only on a second miss inserts the row with
 * `startAt + 1` and issues `startAt`. The seed is part of the issuing transaction, so a rolled-back first issuance
 * leaves no row behind. The loser of a first-issuance insert race fails
 * on [AR_NUMBER_SEQUENCE_KEY], which the service maps to 409.
 */
class ArNumberSequenceRepositoryImpl(
    private val engine: DatabaseEngine,
) : ArNumberSequenceRepository {
    private val queries = AccountingDatabases.create(engine.driver).arNumberQueries

    override fun nextNumber(
        prefix: String,
        year: Int,
        startAt: Long,
        padding: Int,
    ): String {
        require(prefix.isNotBlank()) { "AR number prefix must not be blank" }
        require(startAt >= 1L) { "AR number startAt must be at least 1, was $startAt" }

        val issued = if (increment(prefix, year)) readBackIssued(prefix, year) else seededIssued(prefix, year, startAt)
        return "$prefix-$year-${issued.toString().padStart(padding, '0')}"
    }

    /** The year's first number, seeding its row under [AccountingLocks.AR_NUMBER_SEED] unless a concurrent seeder did. */
    private fun seededIssued(
        prefix: String,
        year: Int,
        startAt: Long,
    ): Long {
        engine.writeLock.lock(AccountingLocks.AR_NUMBER_SEED)
        if (increment(prefix, year)) return readBackIssued(prefix, year)
        queries.insert(prefix, year.toLong(), startAt + 1)
        return startAt
    }

    private fun increment(
        prefix: String,
        year: Int,
    ): Boolean = queries.increment(prefix, year.toLong()).value == 1L

    private fun readBackIssued(
        prefix: String,
        year: Int,
    ): Long {
        val nextValue =
            checkNotNull(queries.find(prefix, year.toLong()).executeAsOneOrNull()) {
                "ar_number_sequence row for $prefix/$year vanished after its increment"
            }
        return nextValue - 1
    }
}
