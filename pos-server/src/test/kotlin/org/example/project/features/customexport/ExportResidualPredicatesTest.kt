package org.example.project.features.customexport

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.features.allocation.domain.service.OpenResidual
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.ExportResidualPredicates
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.invoiceBookingRow
import org.example.project.testutils.seed.documents.invoiceRow
import org.example.project.testutils.seed.documents.salesInvoiceRow
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The export's restated "Nur offene" cascades select exactly the rows accounting's shared queries select.
 *
 * `ExportResidualPredicates` restates `OpenResidual.SALES_INVOICE_OPEN_SQL` and `OpenResidual.INVOICE_OPEN_SQL`
 * (the predicates `AllocationQueue.sq`, `SalesInvoice.sq` and `MatchCandidates.sq` write, pinned to one spelling
 * by `ResidualPredicateSpellingTest`) as [ExportPredicate]s, because the export's runner renders its own SQL.
 * This is the guard on that restatement: over fixture rows covering every level of the cascade —
 * `open_amount`, `amount_due` and the gross each NULL, `0.00`, `-5.00` or `12.50`, every status, an invoice
 * with no booking, a booking not yet paid and a paid one — both must pick the same ids.
 *
 * The expected side of the whole toggle is the allocation queue's open page (`AllocationQueue.sq`
 * `selectOpenSalesInvoiceIds`/`selectOpenInvoiceIds` on the TestDb engine, Postgres); the expected side of
 * each half is the fixture's own values through `OpenResidual`'s Kotlin twin, because no shared query states
 * a half alone. The restatement is evaluated through the test-only [translate] below, independent of the
 * export's renderer. `ExportResidualParityContract` (`:backoffice-server`) compares the same two through the
 * export runner on SQLite and Postgres.
 */
@Tag("testdb")
@DisplayName("Export residual predicates")
class ExportResidualPredicatesTest {
    private val stamp = LocalDateTime.parse("2026-03-01T10:00")

    /** Every value one cascade column takes in the fixture. */
    private val levels: List<BigDecimal?> = listOf(null, BigDecimal("0.00"), BigDecimal("-5.00"), BigDecimal("12.50"))

    @Test
    fun `the restated outgoing-invoice cascade selects the same invoices as the shared open query`() {
        exportTest { shop ->
            val seeded = seedSalesInvoices(shop)

            val original = queueOpenSalesInvoiceIds()
            val restated =
                salesInvoiceIds(
                    translate(
                        ExportPredicate.And(
                            listOf(ExportResidualPredicates.salesInvoiceStillOpen, ExportResidualPredicates.salesInvoiceIssued),
                        ),
                    ),
                )

            assertEquals(original, restated)
            assertNonTrivial(original, salesInvoiceIds(Sql.TRUE))
            assertEquals(
                seeded.filter { OpenResidual.salesInvoiceOpen(it.open, it.due, it.gross) != null }.ids(),
                salesInvoiceIds(translate(ExportResidualPredicates.salesInvoiceStillOpen)),
            )
            assertEquals(
                seeded.filter { it.state == SalesInvoiceStatus.ISSUED.name }.ids(),
                salesInvoiceIds(translate(ExportResidualPredicates.salesInvoiceIssued)),
            )
        }
    }

    @Test
    fun `the restated incoming-invoice cascade selects the same invoices as the shared open query`() {
        exportTest { shop ->
            val seeded = seedInvoices()

            val original = queueOpenInvoiceIds()
            val restated =
                invoiceIds(
                    translate(
                        ExportPredicate.And(listOf(ExportResidualPredicates.invoiceStillOpen, ExportResidualPredicates.invoiceUnpaid)),
                    ),
                )

            assertEquals(original, restated)
            assertNonTrivial(original, invoiceIds(Sql.TRUE))
            assertEquals(
                seeded.filter { OpenResidual.invoiceOpen(it.open, it.due, it.gross) != null }.ids(),
                invoiceIds(translate(ExportResidualPredicates.invoiceStillOpen)),
            )
            assertEquals(
                seeded.filter { it.state != Booking.PAID.name }.ids(),
                invoiceIds(translate(ExportResidualPredicates.invoiceUnpaid)),
            )
        }
    }

    /** The review-focus cases, pinned by name so a failure says which one broke. */
    @Test
    fun `a zero or negative residual is not open, a NULL residual falls through to amount_due`() {
        exportTest { shop ->
            val zero = salesInvoice(shop, SalesInvoiceStatus.ISSUED, open = BigDecimal("0.00"), due = BigDecimal("12.50"), gross = BigDecimal("12.50"))
            val negative = salesInvoice(shop, SalesInvoiceStatus.ISSUED, open = BigDecimal("-5.00"), due = BigDecimal("12.50"), gross = BigDecimal("12.50"))
            val fallsThrough = salesInvoice(shop, SalesInvoiceStatus.ISSUED, open = null, due = BigDecimal("12.50"), gross = null)

            val open = salesInvoiceIds(translate(ExportResidualPredicates.salesInvoiceStillOpen))

            assertTrue(zero !in open, "open_amount 0.00 is settled")
            assertTrue(negative !in open, "open_amount -5.00 is not owed")
            assertTrue(fallsThrough in open, "open_amount NULL with amount_due 12.50 is open")
        }
    }

    private fun assertNonTrivial(
        selected: List<Long>,
        all: List<Long>,
    ) {
        assertTrue(selected.isNotEmpty(), "the fixture must contain open rows, or the equality proves nothing")
        assertTrue(selected.size < all.size, "the fixture must contain closed rows, or the equality proves nothing")
    }

    /** One seeded row: its id, its status or booking state, and the three cascade inputs as `Decimal`s. */
    private data class Seeded(
        val id: Long,
        val state: String,
        val open: Decimal?,
        val due: Decimal?,
        val gross: Decimal?,
    )

    private fun List<Seeded>.ids(): List<Long> = map { it.id }.sorted()

    private fun BigDecimal?.decimal(): Decimal? = this?.let { Decimal.parse(it.toPlainString()) }

    private fun TestDbScope.seedSalesInvoices(shop: Long): List<Seeded> =
        SalesInvoiceStatus.entries.flatMap { status ->
            levels.flatMap { open ->
                levels.flatMap { due ->
                    levels.map { gross ->
                        Seeded(salesInvoice(shop, status, open, due, gross), status.name, open.decimal(), due.decimal(), gross.decimal())
                    }
                }
            }
        }

    private fun TestDbScope.seedInvoices(): List<Seeded> =
        listOf(Booking.NONE, Booking.UNPAID, Booking.PAID).flatMap { booking ->
            levels.flatMap { open ->
                levels.flatMap { due ->
                    levels.map { gross -> Seeded(invoice(booking, open, due, gross), booking.name, open.decimal(), due.decimal(), gross.decimal()) }
                }
            }
        }

    /** The allocation queue's open outgoing invoices: `AllocationQueue.sq` with no filter, ids sorted. */
    private fun TestDbScope.queueOpenSalesInvoiceIds(): List<Long> =
        seed.read {
            seed
                .repository<AllocationQueueRepository>()
                .openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = QUEUE_PAGE, offset = 0)
                .map { it.id }
                .sorted()
        }

    /** The allocation queue's open incoming invoices: `AllocationQueue.sq` with no filter, ids sorted. */
    private fun TestDbScope.queueOpenInvoiceIds(): List<Long> =
        seed.read {
            seed
                .repository<AllocationQueueRepository>()
                .openInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null, limit = QUEUE_PAGE, offset = 0)
                .map { it.id }
                .sorted()
        }

    private var counter = 0

    private fun TestDbScope.salesInvoice(
        shop: Long,
        status: SalesInvoiceStatus,
        open: BigDecimal?,
        due: BigDecimal?,
        gross: BigDecimal?,
    ): Long =
        seed.salesInvoiceRow(
            shop,
            "AR-${counter++}",
            status = status.name,
            buyerName = "Musterfirma GmbH",
            gross = gross?.toPlainString(),
            openAmount = open?.toPlainString(),
            amountDue = due?.toPlainString(),
            stamp = stamp,
        )

    private enum class Booking { NONE, UNPAID, PAID }

    private fun TestDbScope.invoice(
        booking: Booking,
        open: BigDecimal?,
        due: BigDecimal?,
        gross: BigDecimal?,
    ): Long {
        val invoiceId =
            seed.invoiceRow(
                supplierId = null,
                issueDate = stamp,
                gross = gross?.toPlainString(),
                createdAt = stamp,
                invoiceNumber = "ER-${counter++}",
                openAmount = open?.toPlainString(),
                amountDue = due?.toPlainString(),
            )
        if (booking != Booking.NONE) seed.invoiceBookingRow(invoiceId, if (booking == Booking.PAID) stamp else null)
        return invoiceId
    }

    /** A condition as SQL text plus its parameters, in order. */
    private data class Sql(
        val text: String,
        val params: List<Any?>,
    ) {
        companion object {
            val TRUE = Sql("TRUE", emptyList())
        }
    }

    private fun TestDbScope.salesInvoiceIds(predicate: Sql): List<Long> =
        sql.longs("SELECT sales_invoice.id FROM sales_invoice WHERE ${predicate.text} ORDER BY sales_invoice.id", *predicate.params.toTypedArray())

    private fun TestDbScope.invoiceIds(predicate: Sql): List<Long> =
        sql.longs(
            "SELECT invoice.id FROM invoice LEFT JOIN invoice_booking ON invoice_booking.invoice_id = invoice.id " +
                "WHERE ${predicate.text} ORDER BY invoice.id",
            *predicate.params.toTypedArray(),
        )

    /**
     * Test-only: an [ExportPredicate] as the SQL condition it states, written here by hand. Kept independent of the
     * runner's SQL renderer, so the equivalence it proves does not depend on the runner.
     */
    private fun translate(predicate: ExportPredicate): Sql =
        when (predicate) {
            is ExportPredicate.Eq -> Sql("${column(predicate.table, predicate.column)} = ?", listOf(predicate.value))
            is ExportPredicate.Neq -> Sql("${column(predicate.table, predicate.column)} <> ?", listOf(predicate.value))
            is ExportPredicate.IsNull -> Sql("${column(predicate.table, predicate.column)} IS NULL", emptyList())
            is ExportPredicate.IsTrue -> Sql("${column(predicate.table, predicate.column)} = TRUE", emptyList())
            is ExportPredicate.IsFalse -> Sql("${column(predicate.table, predicate.column)} = FALSE", emptyList())
            is ExportPredicate.Positive -> Sql("${column(predicate.table, predicate.column)} > 0", emptyList())
            // Runner-built range bounds; the cascades under test never use them.
            is ExportPredicate.AtLeast, is ExportPredicate.AtMost -> error("not a catalogue predicate: $predicate")
            is ExportPredicate.And -> combine(predicate.parts.map(::translate), "AND")
            is ExportPredicate.Or -> combine(predicate.parts.map(::translate), "OR")
        }

    private fun combine(
        parts: List<Sql>,
        operator: String,
    ): Sql = Sql(parts.joinToString(" $operator ") { "(${it.text})" }, parts.flatMap { it.params })

    private fun column(
        table: String,
        column: String,
    ): String = "$table.$column"

    private companion object {
        /** Larger than either fixture, so one page holds every open row. */
        const val QUEUE_PAGE = 1_000
    }
}
