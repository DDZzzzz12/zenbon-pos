package org.example.project.features.allocation

import org.example.project.features.allocation.domain.service.OpenResidual
import org.example.project.money.Decimal
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [OpenResidual]'s Kotlin twins: what an invoice still owes, decided by the first **stated** term of
 * `open_amount` → `amount_due` → gross and kept only when positive.
 *
 * The settled-to-zero row is the load-bearing one. `open_amount` is NULL until the allocation writer first
 * touches an invoice, so the cascade must fall through a NULL, and it must stop at a stated zero: falling
 * through it would resurrect a settled invoice at its gross. SQL `COALESCE` behaves the same way (it skips
 * NULLs only), which is why the shared queries may write the cascade as `COALESCE(...) > 0`; the shared SQL
 * is pinned against the export's restatement by `ExportResidualPredicatesTest` and `ExportResidualParityContract`.
 */
@DisplayName("Open residual")
class OpenResidualTest {
    private fun d(value: String?): Decimal? = value?.let(Decimal::parse)

    /** Both twins, so a case proven for one is proven for the other. */
    private val twins: List<(Decimal?, Decimal?, Decimal?) -> Decimal?> = listOf(OpenResidual::invoiceOpen, OpenResidual::salesInvoiceOpen)

    private fun assertOpen(
        expected: String?,
        open: String?,
        due: String?,
        gross: String?,
        message: String,
    ) = twins.forEach { twin -> assertEquals(d(expected), twin(d(open), d(due), d(gross)), message) }

    @Test
    fun `the cascade picks the first stated column, zero included`() {
        assertOpen("119.0000", open = "119.0000", due = "119.0000", gross = "119.0000", "a positive residual decides")
        assertOpen(null, open = "0.0000", due = "119.0000", gross = "119.0000", "a stated zero open amount closes it")
        assertOpen("80.0000", open = null, due = "80.0000", gross = "119.0000", "a NULL open amount falls through to amount_due")
        assertOpen(null, open = null, due = "0.0000", gross = "119.0000", "a stated zero amount_due closes it")
        assertOpen("119.0000", open = null, due = null, gross = "119.0000", "both NULL: the gross decides")
        assertOpen(null, open = null, due = null, gross = "0.0000", "a zero gross is not owed")
        assertOpen(null, open = null, due = null, gross = null, "nothing stated: nothing is owed")
    }

    @Test
    fun `an invoice settled to an open amount of zero is closed, not fully unpaid`() {
        assertOpen(null, open = "0.0000", due = "119.0000", gross = "119.0000", "falling through the stated zero would resurrect it at its gross")
    }

    @Test
    fun `a negative stated term is not owed and does not fall through`() {
        assertOpen(null, open = "-5.0000", due = "119.0000", gross = "119.0000", "a negative open amount stops the cascade")
        assertOpen(null, open = null, due = "-5.0000", gross = "119.0000", "a negative amount_due stops the cascade")
        assertOpen("0.0001", open = "0.0001", due = null, gross = null, "the smallest positive residual is open")
    }

    /** The status gate is the caller's: the SQL fragments carry it, the Kotlin twins do not. */
    @Test
    fun `the SQL fragments carry the lifecycle gate of their side`() {
        listOf(OpenResidual.SALES_INVOICE_OPEN_SQL, OpenResidual.INVOICE_OPEN_SQL).forEach {
            assertTrue(it.startsWith("(COALESCE(") && it.contains(") + 0.0) > 0 AND "), "the cascade comes first: $it")
        }
        assertTrue(OpenResidual.SALES_INVOICE_OPEN_SQL.endsWith("AND sales_invoice.status = 'ISSUED'"), "a draft or a cancellation never qualifies")
        assertTrue(OpenResidual.INVOICE_OPEN_SQL.endsWith("AND invoice_booking.paid_at IS NULL"), "a paid invoice never qualifies")
    }
}
