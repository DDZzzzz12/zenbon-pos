package org.example.project.features.allocation

import kotlinx.datetime.LocalDateTime
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.allocation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two money sums of the payment buckets (Rechnungen: offen/überfällig, überzahlt) against the SQL
 * they are computed with today, written out here: `SUM(COALESCE(open_amount, amount_due,
 * tax_inclusive_total))` over the open-invoice cascade and `-SUM(open_amount)` over `open_amount < 0`.
 *
 * The sums are about to leave SQL (no money `SUM` in shared queries), so this pins that the new
 * reduction gives the same figure for every residual pattern and every filter combination. The
 * repository is the production one on TestDb (step 5 S4i), the rows are row writes, and the SQL runs as plain JDBC.
 */
@Tag("testdb")
@DisplayName("Allocation queue bucket sums — parity with the SQL sums")
class AllocationQueueSumParityTest : AccountingScopeTest() {
    private data class Ids(
        val supplierA: Long,
        val supplierB: Long,
    )

    private val bookedFromEdge = LocalDateTime(2026, 3, 1, 0, 0)
    private val asOf = LocalDateTime(2026, 3, 15, 9, 30)

    private fun queue(): AllocationQueueRepository = repository()

    @Test
    fun `the open and overpaid sums equal the SQL sums for every filter combination`() {
        val ids = seed()
        var compared = 0
        tx {
            for (supplier in listOf(null, ids.supplierA, ids.supplierB)) {
                for (overdue in listOf(null, asOf)) {
                    for (bookedFrom in listOf(null, bookedFromEdge)) {
                        val expected = expectedOpenSum(supplier, overdue, bookedFrom)
                        val actual = queue().sumOpenInvoices(supplier, overdue, bookedFrom)
                        assertEquals(
                            0,
                            expected.compareTo(actual),
                            "open sum supplier=$supplier overdue=$overdue bookedFrom=$bookedFrom: SQL $expected, repository $actual",
                        )
                        compared++
                    }
                }
            }
            for (bookedFrom in listOf(null, bookedFromEdge)) {
                val expected = expectedOverpaidSum(bookedFrom)
                val actual = queue().sumOverpaidInvoices(bookedFrom)
                assertEquals(0, expected.compareTo(actual), "overpaid sum bookedFrom=$bookedFrom: SQL $expected, repository $actual")
                compared++
            }
            // The fixture must exercise every bucket, or a parity of zeros proves nothing.
            assertTrue(expectedOpenSum(null, null, null).signum() > 0)
            assertTrue(expectedOpenSum(null, asOf, null).signum() > 0)
            assertTrue(expectedOverpaidSum(null).signum() > 0)
            assertTrue(expectedOpenSum(null, null, null) != expectedOpenSum(null, null, bookedFromEdge))
            assertTrue(expectedOverpaidSum(null) != expectedOverpaidSum(bookedFromEdge))
        }
        assertEquals(14, compared)
    }

    // ── the SQL computed today, spelled out ──────────────────────────────────────────────────────

    private fun expectedOpenSum(
        supplierId: Long?,
        overdueAsOf: LocalDateTime?,
        bookedFrom: LocalDateTime?,
    ): BigDecimal {
        val where =
            buildList {
                add(
                    "(invoice.open_amount > 0 OR (invoice.open_amount IS NULL AND (invoice.amount_due > 0 OR " +
                        "(invoice.amount_due IS NULL AND invoice.tax_inclusive_total > 0))))",
                )
                add("invoice_booking.paid_at IS NULL")
                if (supplierId != null) add("invoice.supplier_id = $supplierId")
                if (overdueAsOf != null) {
                    add("invoice.due_date IS NOT NULL AND invoice.due_date < ${timestamp(startOfDay(overdueAsOf))}")
                }
                if (bookedFrom != null) add("(invoice.issue_date IS NULL OR invoice.issue_date >= ${timestamp(bookedFrom)})")
            }.joinToString(" AND ")
        return scalar(
            "SELECT SUM(COALESCE(invoice.open_amount, invoice.amount_due, invoice.tax_inclusive_total)) " +
                "FROM invoice LEFT JOIN invoice_booking ON invoice_booking.invoice_id = invoice.id WHERE $where",
        )
    }

    private fun expectedOverpaidSum(bookedFrom: LocalDateTime?): BigDecimal {
        val period = bookedFrom?.let { " AND (invoice.issue_date IS NULL OR invoice.issue_date >= ${timestamp(it)})" } ?: ""
        return scalar("SELECT SUM(invoice.open_amount) FROM invoice WHERE invoice.open_amount < 0$period").negate()
    }

    private fun scalar(sql: String): BigDecimal = db.sql.query(sql, emptyArray()) { rs -> if (rs.next()) rs.getBigDecimal(1) else null } ?: BigDecimal.ZERO

    private fun startOfDay(at: LocalDateTime) = LocalDateTime(at.date, kotlinx.datetime.LocalTime(0, 0))

    private fun timestamp(at: LocalDateTime): String {
        fun two(n: Int) = n.toString().padStart(2, '0')
        return "TIMESTAMP '${at.year}-${two(at.month.ordinal + 1)}-${two(at.day)} ${two(at.hour)}:${two(at.minute)}:${two(at.second)}'"
    }

    // ── fixture ──────────────────────────────────────────────────────────────────────────────────

    /** One row per residual pattern; four-decimal values throughout so a rounding sum would show. */
    private fun seed(): Ids =
        tx {
            val shopId = seededShopId

            fun supplier(name: String): Long {
                val partner =
                    fx.partners.insert {
                        this.shopId = shopId
                        this.name = name
                        normalizedName = name.lowercase()
                    }
                return fx.suppliers.insert { this.partnerId = partner.id }.id
            }
            val a = supplier("Lieferant A")
            val b = supplier("Lieferant B")

            var n = 0

            fun invoice(
                open: String?,
                due: String?,
                gross: String?,
                supplier: Long? = a,
                dueDate: LocalDateTime? = null,
                issueDate: LocalDateTime? = LocalDateTime(2026, 3, 10, 0, 0),
                paidAt: LocalDateTime? = null,
                booking: Boolean = paidAt != null,
            ) {
                n++
                val id =
                    fx.invoices
                        .insert {
                            invoiceNumber = "SUM-$n"
                            openAmount = open?.let(::BigDecimal)
                            amountDue = due?.let(::BigDecimal)
                            taxInclusiveTotal = gross?.let(::BigDecimal)
                            supplierId = supplier
                            this.dueDate = dueDate
                            this.issueDate = issueDate
                            createdAt = LocalDateTime(2026, 3, 1, 8, 0)
                        }.id
                if (booking) {
                    fx.bookings.insert {
                        invoiceId = id
                        this.paidAt = paidAt
                    }
                }
            }

            // open_amount decides when present
            invoice(open = "10.1234", due = "999.0000", gross = "999.0000")
            invoice(open = "0.0000", due = "50.0000", gross = "50.0000")
            invoice(open = "-20.5001", due = "100.0000", gross = "100.0000")
            invoice(open = "-0.0001", due = null, gross = null, issueDate = LocalDateTime(2026, 2, 28, 23, 59))
            invoice(open = "-3.3333", due = null, gross = null, issueDate = null)
            // open_amount NULL: amount_due decides
            invoice(open = null, due = "33.3333", gross = "40.0000", supplier = b)
            invoice(open = null, due = "0.0000", gross = "40.0000")
            invoice(open = null, due = "-5.0000", gross = "40.0000")
            // both NULL: the gross decides
            invoice(open = null, due = null, gross = "77.7777", supplier = b)
            invoice(open = null, due = null, gross = "0.0000")
            invoice(open = null, due = null, gross = "-1.0000")
            invoice(open = null, due = null, gross = null)
            // a paid booking takes an otherwise open invoice out; an unpaid booking does not
            invoice(open = "60.0000", due = null, gross = null, paidAt = LocalDateTime(2026, 3, 12, 0, 0))
            invoice(open = "6.0006", due = null, gross = null, booking = true, supplier = null)
            // the overpaid bucket ignores paid_at: a paid, overpaid invoice still counts there
            invoice(open = "-7.0007", due = null, gross = null, paidAt = LocalDateTime(2026, 3, 12, 0, 0))
            // overdue edges: before, on and after the as-of day, and no due date
            invoice(open = "1.0001", due = null, gross = null, dueDate = LocalDateTime(2026, 3, 14, 23, 59))
            invoice(open = "2.0002", due = null, gross = null, dueDate = LocalDateTime(2026, 3, 15, 0, 0))
            invoice(open = "4.0004", due = null, gross = null, dueDate = LocalDateTime(2026, 3, 16, 0, 0), supplier = b)
            // Buchungsbeginn edges: just before, exactly on, and no issue date
            invoice(open = "8.0008", due = null, gross = null, issueDate = LocalDateTime(2026, 2, 28, 23, 59))
            invoice(open = "16.0016", due = null, gross = null, issueDate = bookedFromEdge)
            invoice(open = null, due = null, gross = "32.0032", issueDate = null, dueDate = LocalDateTime(2026, 1, 1, 0, 0))
            Ids(supplierA = a, supplierB = b)
        }
}
