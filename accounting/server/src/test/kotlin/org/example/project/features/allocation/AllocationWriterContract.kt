package org.example.project.features.allocation

import org.example.project.core.locks.AccountingLocks
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * What [org.example.project.features.allocation.data.service.AllocationWriter] must do on every engine: write
 * the allocation and recompute both residuals from the surviving rows (exact, scale 4, never clamped), take
 * `AccountingLocks.ALLOCATION_LEDGER` on every write, and restore both residuals on removal.
 */
abstract class AllocationWriterContract : AllocationContractBase() {
    @Test
    fun `allocating part of an entry to an invoice reduces both residuals, and removing it restores them`() {
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "100") }
        val entry = entry("100")

        val written = write { writer.allocate(bankTo(AllocationTargetKind.INVOICE, entry, "40.00", invoiceId = invoice)) }
        assertEquals(BigDecimal("60.0000"), invoiceOpen(invoice))
        assertEquals(BigDecimal("60.0000"), entryOpen(entry))

        write { writer.remove(written.id) }
        assertEquals(BigDecimal("100.0000"), invoiceOpen(invoice))
        assertEquals(BigDecimal("100.0000"), entryOpen(entry))
        assertNull(read { allocations.findById(written.id) })
    }

    @Test
    fun `the residual is recomputed exactly from every surviving row and is never clamped`() {
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, amountDue = "100", grossTotal = "119") }
        val first = entry("33.3333")
        val second = entry("33.3333")
        val third = entry("60")

        write {
            writer.allocate(bankTo(AllocationTargetKind.INVOICE, first, "33.3333", invoiceId = invoice))
            writer.allocate(bankTo(AllocationTargetKind.INVOICE, second, "33.3333", invoiceId = invoice))
        }
        assertEquals(BigDecimal("33.3334"), invoiceOpen(invoice), "amount_due wins over the gross, four decimals exact")

        write { writer.allocate(bankTo(AllocationTargetKind.INVOICE, third, "60", invoiceId = invoice)) }
        assertEquals(BigDecimal("-26.6666"), invoiceOpen(invoice), "an overpayment stays visible as a negative residual")
        assertEquals(BigDecimal("0.0000"), entryOpen(third))
    }

    @Test
    fun `an outgoing invoice's residual follows amount_due, then the gross`() {
        val withDue = write { AccountingTestRows.salesInvoice(engine, amountDue = "80", grossTotal = "100") }
        val grossOnly = write { AccountingTestRows.salesInvoice(engine, grossTotal = "50") }
        val entry = entry("200")

        write {
            writer.allocate(bankTo(AllocationTargetKind.SALES_INVOICE, entry, "30", salesInvoiceId = withDue))
            writer.allocate(bankTo(AllocationTargetKind.SALES_INVOICE, entry, "20.5", salesInvoiceId = grossOnly))
        }

        assertEquals(BigDecimal("50.0000"), salesInvoiceOpen(withDue))
        assertEquals(BigDecimal("29.5000"), salesInvoiceOpen(grossOnly))
        assertEquals(BigDecimal("149.5000"), entryOpen(entry))
    }

    @Test
    fun `an instalment without an expected amount keeps a null residual`() {
        val contract = write { AccountingTestRows.contract(engine, "Strom") }
        val expected = write { AccountingTestRows.instalment(engine, contract, at("2026-03-01T00:00:00"), expectedAmount = "50") }
        val variable = write { AccountingTestRows.instalment(engine, contract, at("2026-04-01T00:00:00")) }
        val entry = entry("100")

        write {
            writer.allocate(bankTo(AllocationTargetKind.CONTRACT_INSTALMENT, entry, "20", instalmentId = expected))
            writer.allocate(bankTo(AllocationTargetKind.CONTRACT_INSTALMENT, entry, "30", instalmentId = variable))
        }

        assertEquals(BigDecimal("30.0000"), instalmentOpen(expected))
        assertNull(instalmentOpen(variable), "nothing expected is not nothing owed")
    }

    @Test
    fun `a terminal target reduces only the source, a cash-book source only the target`() {
        val entry = entry("9.99")
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "42.5") }
        val header = write { AccountingTestRows.kassenbuchHeader(engine) }

        write {
            writer.allocate(bankTo(AllocationTargetKind.FEE, entry, "9.99"))
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.CASH_BOOK_ENTRY,
                    targetKind = AllocationTargetKind.INVOICE,
                    amount = BigDecimal("42.50"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    kassenbuchHeaderId = header,
                    invoiceId = invoice,
                ),
            )
        }

        assertEquals(BigDecimal("0.0000"), entryOpen(entry))
        assertEquals(BigDecimal("0.0000"), invoiceOpen(invoice))
    }

    @Test
    fun `every write takes the allocation ledger key, and an unknown removal changes nothing`() {
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10") }
        val entry = entry("10")

        val written = write { writer.allocate(bankTo(AllocationTargetKind.INVOICE, entry, "10", invoiceId = invoice)) }
        write { writer.remove(written.id) }
        write { writer.remove(999_999) }

        assertEquals(List(3) { AccountingLocks.ALLOCATION_LEDGER }, lock.keys)
        assertEquals(BigDecimal("10.0000"), invoiceOpen(invoice))
    }

    @Test
    fun `a source without its id is refused before anything is written`() {
        assertFailsWith<IllegalArgumentException> {
            write { writer.allocate(bankTo(AllocationTargetKind.FEE, null, "1")) }
        }
        assertEquals(emptyList(), lock.keys)
    }
}
