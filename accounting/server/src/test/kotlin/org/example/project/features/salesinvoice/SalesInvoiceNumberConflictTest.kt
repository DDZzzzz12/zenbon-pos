package org.example.project.features.salesinvoice

import io.ktor.http.HttpStatusCode
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DbErrors
import org.example.project.db.postgres.PostgresErrors
import org.example.project.db.sqlite.SqliteErrors
import org.example.project.features.salesinvoice.data.service.ArNumberConflict
import org.example.project.infrastructure.errors.PosException
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A sales-invoice numbering race that the database reports rather than resolves is a 409 the client may retry,
 * never a 500 — and nothing else is swept into that 409. The mapping goes through the engine's [DbErrors], so each
 * case is shown with the errors each engine raises: Postgres by SQLState and constraint
 * name, SQLite by message.
 */
class SalesInvoiceNumberConflictTest {
    private val sqlite = SqliteErrors()

    private fun postgres(
        state: String,
        message: String = "",
    ) = RuntimeException("driver", SQLException(message, state))

    private fun sqlite(message: String) = RuntimeException("driver", SQLException(message))

    private fun assertConflict(
        e: Throwable,
        errors: DbErrors,
        label: String,
    ) {
        val conflict = ArNumberConflict.toConflictOrNull(e, errors)
        assertEquals(PosErrorCode.SALES_INVOICE_NUMBER_COLLISION, conflict?.code, label)
        assertEquals(HttpStatusCode.Conflict, conflict?.httpStatus, label)
    }

    @Test
    fun `serialization failure, lock not available and deadlock are a 409 on Postgres`() {
        for (state in listOf("40001", "55P03", "40P01")) assertConflict(postgres(state), PostgresErrors, state)
    }

    @Test
    fun `a busy database is a 409 on SQLite`() {
        assertConflict(sqlite("[SQLITE_BUSY] The database file is locked (database is locked)"), sqlite, "SQLITE_BUSY")
    }

    @Test
    fun `a duplicate counter row or invoice number is a 409 on Postgres`() {
        for (constraint in listOf("ar_number_sequence_prefix_year_unique", "sales_invoice_invoice_number_unique")) {
            val e = postgres("23505", "duplicate key value violates unique constraint \"$constraint\"")
            assertConflict(e, PostgresErrors, constraint)
        }
    }

    @Test
    fun `a duplicate counter row or invoice number is a 409 on SQLite`() {
        for (columns in listOf("ar_number_sequence.prefix, ar_number_sequence.year", "sales_invoice.invoice_number")) {
            val e = sqlite("[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed (UNIQUE constraint failed: $columns)")
            assertConflict(e, sqlite, columns)
        }
    }

    @Test
    fun `other unique violations, other SQL errors and PosExceptions are left alone`() {
        assertNull(
            ArNumberConflict.toConflictOrNull(
                postgres("23505", "violates unique constraint \"sales_invoice_one_live_per_bill\""),
                PostgresErrors,
            ),
        )
        assertNull(
            ArNumberConflict.toConflictOrNull(sqlite("UNIQUE constraint failed: sales_invoice.bill_id"), sqlite),
        )
        assertNull(ArNumberConflict.toConflictOrNull(postgres("23503", "foreign key"), PostgresErrors))
        assertNull(ArNumberConflict.toConflictOrNull(IllegalStateException("no SQL at all"), PostgresErrors))
        assertNull(
            ArNumberConflict.toConflictOrNull(
                PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.BadRequest, "bad", cause = SQLException("x", "40001")),
                PostgresErrors,
            ),
        )
    }
}
