package org.example.project.features.allocation

import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * What [org.example.project.features.allocation.data.repository.AllocationQueueRepositoryImpl] must do on every
 * engine: the work lists' predicates, their orders with an id tie-break, decimals ordered as numbers, and the two
 * bucket sums added exactly in Kotlin.
 */
abstract class AllocationQueueRepositoryContract : AllocationContractBase() {
    @Test
    fun `the queue lists resolved, non-duplicate entries newest first with ties by id`() {
        val older = entry("10", valueDate = "2026-03-01T00:00:00")
        val tieLow = entry("10", valueDate = "2026-03-05T00:00:00")
        val tieHigh = entry("10", valueDate = "2026-03-05T00:00:00")
        val unresolvedStatement = write { AccountingTestRows.bankStatement(engine, AccountingTestRows.document(engine), null) }
        write { AccountingTestRows.bankTransaction(engine, unresolvedStatement, "10", at("2026-03-09T00:00:00")) }
        val statement = resolvedStatement()
        write { AccountingTestRows.bankTransaction(engine, statement, "10", at("2026-03-09T00:00:00"), duplicateOf = older) }

        assertEquals(listOf(tieHigh, tieLow, older), read { queue.queue(false, null, 10, 0) }.map { it.id })
        assertEquals(3L, read { queue.countQueue(false, null) })
        assertEquals(listOf(tieLow), read { queue.queue(false, null, 1, 1) }.map { it.id }, "paging is deterministic")
        assertEquals(listOf(tieHigh, tieLow), read { queue.queue(false, at("2026-03-05T00:00:00"), 10, 0) }.map { it.id })
    }

    @Test
    fun `unassigned means a residual above zero, a NULL residual being the whole amount`() {
        val untouched = entry("10")
        val partly = entry("10", openAmount = "0.0001")
        entry("10", openAmount = "0")
        entry("10", openAmount = "-1")

        assertEquals(setOf(untouched, partly), read { queue.queue(true, null, 10, 0) }.map { it.id }.toSet())
        assertEquals(2L, read { queue.countQueue(true, null) })
    }

    @Test
    fun `open invoices coalesce the residual, skip paid ones, order by due date with undated last`() {
        val undated = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10") }
        val late = write { AccountingTestRows.invoice(engine, supplierId = null, amountDue = "5", dueDate = at("2026-03-02T00:00:00")) }
        val early = write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "1", dueDate = at("2026-03-01T00:00:00")) }
        val settled = write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "0", grossTotal = "10") }
        val paid = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10") }
        write { AccountingTestRows.booking(engine, paid, paidAt = at("2026-03-03T00:00:00")) }

        assertEquals(listOf(early, late, undated), read { queue.openInvoices(null, null, null, 10, 0) }.map { it.id })
        assertEquals(3L, read { queue.countOpenInvoices(null, null, null) })
        // Overdue = due strictly before the start of the asked day.
        assertEquals(listOf(early), read { queue.openInvoices(null, at("2026-03-02T15:00:00"), null, 10, 0) }.map { it.id })
        assertEquals(setOf(early), read { queue.overdueInvoiceIdsAmong(listOf(early, late, undated, settled), at("2026-03-02T15:00:00"), null) })
    }

    @Test
    fun `the overdue lookup takes more than 500 ids`() {
        val overdue = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "1", dueDate = at("2026-01-01T00:00:00")) }
        val asked = (1L..700L).map { 5_000_000 + it } + overdue

        assertEquals(setOf(overdue), read { queue.overdueInvoiceIdsAmong(asked, at("2026-02-01T00:00:00"), null) })
    }

    @Test
    fun `the open sum is the exact residual of exactly the rows the bucket counts`() {
        repeat(3) { write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "33.3333", grossTotal = "100") } }
        write { AccountingTestRows.invoice(engine, supplierId = null, amountDue = "0.0002", grossTotal = "100") }
        write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "-5", grossTotal = "100") }
        write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "0", grossTotal = "100") }

        assertEquals(0, BigDecimal("100.0001").compareTo(read { queue.sumOpenInvoices(null, null, null) }))
        assertEquals(4L, read { queue.countOpenInvoices(null, null, null) })
        assertEquals(0, BigDecimal.ZERO.compareTo(read { queue.sumOpenInvoices(null, at("2020-01-01T00:00:00"), null) }), "empty is zero")
    }

    @Test
    fun `overpaid invoices order by the residual as a number, and their sum is a magnitude`() {
        val small = write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "-1.5", grossTotal = "10") }
        val large = write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "-10", grossTotal = "10") }
        val tie = write { AccountingTestRows.invoice(engine, supplierId = null, openAmount = "-1.5", grossTotal = "10") }
        write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "-50") }

        // As text "-1.5000" would sort before "-10.0000"; as numbers -10 comes first.
        assertEquals(listOf(large, small, tie), read { queue.overpaidInvoices(null, 10, 0) }.map { it.id })
        assertEquals(3L, read { queue.countOverpaidInvoices(null) })
        assertEquals(BigDecimal("13.0000"), read { queue.sumOverpaidInvoices(null) })
    }

    @Test
    fun `open sales invoices are ISSUED ones with a residual, filtered by debtor`() {
        val partner = write { AccountingTestRows.party(engine, "Kunde") }
        val debtor = write { AccountingTestRows.debtor(engine, partner) }
        val second = write { AccountingTestRows.salesInvoice(engine, grossTotal = "10", issueDate = at("2026-03-02T00:00:00"), debtorId = debtor) }
        val first = write { AccountingTestRows.salesInvoice(engine, grossTotal = "10", issueDate = at("2026-03-01T00:00:00")) }
        write { AccountingTestRows.salesInvoice(engine, status = "DRAFT", grossTotal = "10") }
        write { AccountingTestRows.salesInvoice(engine, status = "CANCELLED", grossTotal = "10") }
        write { AccountingTestRows.salesInvoice(engine, openAmount = "0", grossTotal = "10") }

        assertEquals(listOf(first, second), read { queue.openSalesInvoices(null, null, null, 10, 0) }.map { it.id })
        assertEquals(listOf(second), read { queue.openSalesInvoices(debtor, null, null, 10, 0) }.map { it.id })
        assertEquals(1L, read { queue.countOpenSalesInvoices(debtor, null, null) })
    }

    @Test
    fun `open instalments exclude settled and waived ones, a NULL residual being the expected amount`() {
        val contract = write { AccountingTestRows.contract(engine, "Leasing") }
        val later = write { AccountingTestRows.instalment(engine, contract, at("2026-04-01T00:00:00"), expectedAmount = "10") }
        val earlier = write { AccountingTestRows.instalment(engine, contract, at("2026-03-01T00:00:00"), expectedAmount = "10", openAmount = "2") }
        write { AccountingTestRows.instalment(engine, contract, at("2026-05-01T00:00:00"), expectedAmount = "10", openAmount = "0") }
        write { AccountingTestRows.instalment(engine, contract, at("2026-06-01T00:00:00")) }
        val waived = write { AccountingTestRows.instalment(engine, contract, at("2026-07-01T00:00:00"), expectedAmount = "10") }
        write { engine.driver.execute(null, "UPDATE contract_instalment SET status = 'WAIVED' WHERE id = $waived", 0) }

        assertEquals(listOf(earlier, later), read { queue.openInstalments(null, 10, 0) }.map { it.id })
        assertEquals(listOf(later), read { queue.openInstalments(at("2026-04-01T00:00:00"), 10, 0) }.map { it.id })
        assertEquals(2L, read { queue.countOpenInstalments(null) })
    }

    @Test
    fun `allocations for transactions come from the allocation rows`() {
        val entry = entry("10")
        val id = write { writer.allocate(bankTo(AllocationTargetKind.FEE, entry, "4")).id }

        assertEquals(listOf(id), read { queue.allocationsForTransactions(listOf(entry)) }.getValue(entry).map { it.id })
        assertEquals(BigDecimal("6.0000"), read { queue.queue(true, null, 10, 0) }.single().openAmount)
    }
}
