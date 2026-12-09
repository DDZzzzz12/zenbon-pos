package org.example.project.features.salesinvoice.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DbErrorKind
import org.example.project.db.DbErrors
import org.example.project.features.salesinvoice.data.repository.AR_NUMBER_SEQUENCE_KEY
import org.example.project.features.salesinvoice.data.repository.SALES_INVOICE_NUMBER_KEY
import org.example.project.infrastructure.errors.PosException

/**
 * Turns a sales-invoice issuance that lost a race for its §14 number into 409 `SALES_INVOICE_NUMBER_COLLISION`
 * instead of a 500, engine-neutrally through the engine's [DbErrors].
 *
 * The number comes from the year's `ar_number_sequence` row, incremented first and seeded under
 * `AccountingLocks.AR_NUMBER_SEED`, so under READ COMMITTED the issuances of a year serialise and do not collide.
 * What can remain is contention the database reports rather than resolves — [DbErrorKind.SERIALIZATION_FAILURE]
 * (PostgreSQL serialization failure or deadlock) or
 * [DbErrorKind.BUSY] (lock not available; SQLite busy) — and a unique violation on the counter row
 * (two first issuances that both seed it) or on `sales_invoice.invoice_number` (the last line of
 * defence). In every case the transaction rolled back, so the number was not consumed and retrying is safe. A
 * [PosException] and every other violation (e.g. `sales_invoice_one_live_per_bill`) pass through.
 */
object ArNumberConflict {
    private val CONTENTION = setOf(DbErrorKind.SERIALIZATION_FAILURE, DbErrorKind.BUSY)

    /** The 409 for [e], or null when [e] is not a numbering conflict on the engine whose [errors] are given. */
    fun toConflictOrNull(
        e: Throwable,
        errors: DbErrors,
    ): PosException? {
        if (e is PosException) return null
        val isConflict =
            errors.kindOf(e) in CONTENTION ||
                errors.violates(e, AR_NUMBER_SEQUENCE_KEY) ||
                errors.violates(e, SALES_INVOICE_NUMBER_KEY)
        if (!isConflict) return null
        return PosException(
            PosErrorCode.SALES_INVOICE_NUMBER_COLLISION,
            HttpStatusCode.Conflict,
            "Another sales invoice was numbered at the same moment and this one could not be; retry the request",
            cause = e,
        )
    }
}
