package org.example.project.features.allocation

import kotlinx.datetime.LocalDateTime
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.matching.data.service.ReversalProcessor
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The reversal sweep on records, on every engine: a returned debit voids the allocations of the entry it
 * reverses through the writer (both residuals restored), and the reversal is stamped last — in one transaction.
 */
abstract class ReversalProcessorContract : AllocationContractBase() {
    private val processor by lazy { ReversalProcessor(writer, statements) }

    @Test
    fun `a paired reversal voids the allocations of the entry it reverses and is stamped`() {
        val statement = resolvedStatement()
        val original =
            write {
                AccountingTestRows.bankTransaction(engine, statement, "150", at("2026-03-10T00:00:00"), creditDebit = "DBIT", endToEndId = "E2E-1")
            }
        val invoiceA = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "100") }
        val invoiceB = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "50") }
        write {
            writer.allocate(bankTo(AllocationTargetKind.INVOICE, original, "100", invoiceId = invoiceA))
            writer.allocate(bankTo(AllocationTargetKind.INVOICE, original, "50", invoiceId = invoiceB))
        }
        val reversal =
            write {
                AccountingTestRows.bankTransaction(engine, statement, "150", at("2026-03-12T00:00:00"), reversal = true, endToEndId = "E2E-1")
            }
        val swept = now

        val voided = write { processor.sweepAndReport(swept) }

        assertEquals(2, voided.size)
        assertEquals(listOf(original, original), voided.map { it.reversedTransactionId })
        assertEquals(BigDecimal("100.0000"), invoiceOpen(invoiceA))
        assertEquals(BigDecimal("50.0000"), invoiceOpen(invoiceB))
        assertEquals(BigDecimal("150.0000"), entryOpen(original))
        assertEquals(swept, read { statements.transactionsByIds(listOf(reversal)).getValue(reversal).reversalProcessedAt })
        assertEquals(0, write { processor.sweep(swept) }, "a stamped reversal is concluded on")
    }

    @Test
    fun `the stamp is the sweep's last write - every void and restored residual precede it`() {
        val statement = resolvedStatement()
        val original =
            write {
                AccountingTestRows.bankTransaction(engine, statement, "80", at("2026-03-10T00:00:00"), creditDebit = "DBIT", endToEndId = "E2E-5")
            }
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "80") }
        write { writer.allocate(bankTo(AllocationTargetKind.INVOICE, original, "80", invoiceId = invoice)) }
        write { AccountingTestRows.bankTransaction(engine, statement, "80", at("2026-03-12T00:00:00"), reversal = true, endToEndId = "E2E-5") }

        var allocationsLeftAtStamp: Int? = null
        var entryOpenAtStamp: BigDecimal? = null
        val observing =
            object : BankStatementRecordRepository by statements {
                override fun markReversalsProcessed(
                    transactionIds: Collection<Long>,
                    at: LocalDateTime,
                ) {
                    allocationsLeftAtStamp = statements.allocationsOn(listOf(original)).size
                    entryOpenAtStamp = statements.transactionsByIds(listOf(original)).getValue(original).openAmount
                    statements.markReversalsProcessed(transactionIds, at)
                }
            }

        write { ReversalProcessor(writer, observing).sweepAndReport(now) }

        assertEquals(0, allocationsLeftAtStamp, "the allocations are voided before the reversal is stamped")
        assertEquals(BigDecimal("80.0000"), entryOpenAtStamp, "the reversed entry's residual is restored before the stamp")
    }

    @Test
    fun `a reversal on an unresolved statement is neither voided nor stamped`() {
        val unresolved = write { AccountingTestRows.bankStatement(engine, AccountingTestRows.document(engine), null) }
        val reversal = write { AccountingTestRows.bankTransaction(engine, unresolved, "10", reversal = true, endToEndId = "E2E-9") }

        assertEquals(0, write { processor.sweep(now) })
        assertNull(read { statements.transactionsByIds(listOf(reversal)).getValue(reversal).reversalProcessedAt })
    }

    @Test
    fun `a reversal that pairs with nothing voids nothing and is still stamped`() {
        val statement = resolvedStatement()
        val reversal = write { AccountingTestRows.bankTransaction(engine, statement, "77", reversal = true, endToEndId = "E2E-NONE") }

        assertEquals(0, write { processor.sweep(now) })
        assertNotNull(read { statements.transactionsByIds(listOf(reversal)).getValue(reversal).reversalProcessedAt })
    }
}
