package org.example.project.features.allocation

import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What [org.example.project.features.allocation.data.repository.AllocationRepositoryImpl] must do on every engine. */
abstract class AllocationRepositoryContract : AllocationContractBase() {
    @Test
    fun `create stores every column and reads it back at the stored scale`() {
        val entry = entry("100")
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "100") }
        val written =
            write {
                allocations.create(
                    NewAllocation(
                        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                        targetKind = AllocationTargetKind.INVOICE,
                        amount = BigDecimal("12.345"),
                        matchedBy = AllocationMatchedBy.SUGGESTION_ACCEPTED,
                        bankTransactionId = entry,
                        invoiceId = invoice,
                        accountNo = "4400",
                        bookingText = "Rechnung RE-1",
                        matchedSignal = "END_TO_END_ID",
                        ruleId = 7,
                        confidence = BigDecimal("0.95"),
                        note = "Notiz",
                        createdBy = "admin",
                    ),
                )
            }

        assertEquals(
            PaymentAllocationRecord(
                id = written.id,
                sourceKind = "BANK_TRANSACTION",
                bankTransactionId = entry,
                kassenbuchHeaderId = null,
                billId = null,
                targetKind = "INVOICE",
                invoiceId = invoice,
                salesInvoiceId = null,
                contractInstalmentId = null,
                counterKassenbuchHeaderId = null,
                counterBankAccountId = null,
                amount = BigDecimal("12.3450"),
                accountNo = "4400",
                bookingText = "Rechnung RE-1",
                matchedBy = "SUGGESTION_ACCEPTED",
                matchedSignal = "END_TO_END_ID",
                ruleId = 7,
                confidence = BigDecimal("0.9500"),
                note = "Notiz",
                createdAt = now,
                createdBy = "admin",
            ),
            written,
        )
        assertEquals(written, read { allocations.findById(written.id) })
        assertEquals(listOf(BigDecimal("12.3450")), read { allocations.allocatedAmountsForInvoice(invoice) })
        assertEquals(listOf(BigDecimal("12.3450")), read { allocations.allocatedAmountsForBankTransaction(entry) })
    }

    @Test
    fun `allocations by transaction are grouped in id order across more than 500 ids`() {
        val entries = List(3) { entry("10") }
        val ids =
            write {
                listOf(
                    allocations.create(bankTo(AllocationTargetKind.FEE, entries[1], "1")).id,
                    allocations.create(bankTo(AllocationTargetKind.FEE, entries[0], "2")).id,
                    allocations.create(bankTo(AllocationTargetKind.FEE, entries[1], "3")).id,
                )
            }
        val asked = entries + (1L..600L).map { 1_000_000 + it }

        val grouped = read { allocations.byBankTransactions(asked) }

        assertEquals(setOf(entries[0], entries[1]), grouped.keys)
        assertEquals(listOf(ids[0], ids[2]), grouped.getValue(entries[1]).map { it.id })
        assertEquals(listOf(ids[1]), grouped.getValue(entries[0]).map { it.id })
    }

    @Test
    fun `labels name the target invoice, sales invoice and instalment`() {
        val entry = entry("100")
        val invoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10", invoiceNumber = "RE-1") }
        val salesInvoice = write { AccountingTestRows.salesInvoice(engine, grossTotal = "10") }
        val contract = write { AccountingTestRows.contract(engine, "Miete") }
        val instalment = write { AccountingTestRows.instalment(engine, contract, at("2026-05-01T00:00:00"), expectedAmount = "10") }
        val (a, b, c, fee) =
            write {
                listOf(
                    allocations.create(bankTo(AllocationTargetKind.INVOICE, entry, "1", invoiceId = invoice)).id,
                    allocations.create(bankTo(AllocationTargetKind.SALES_INVOICE, entry, "1", salesInvoiceId = salesInvoice)).id,
                    allocations.create(bankTo(AllocationTargetKind.CONTRACT_INSTALMENT, entry, "1", instalmentId = instalment)).id,
                    allocations.create(bankTo(AllocationTargetKind.FEE, entry, "1")).id,
                )
            }

        val labels = read { allocations.labelsFor(listOf(a, b, c, fee, 424242)) }

        assertEquals("RE-1", labels.getValue(a).invoiceNumber)
        assertEquals(null, labels.getValue(b).salesInvoiceNumber, "a draft-shaped row carries no number yet")
        assertEquals("Miete", labels.getValue(c).contractName)
        assertEquals(at("2026-05-01T00:00:00"), labels.getValue(c).instalmentDueDate)
        assertEquals(
            listOf(null, null, null, null),
            labels.getValue(fee).let {
                listOf(it.invoiceNumber, it.salesInvoiceNumber, it.contractName, it.instalmentDueDate)
            },
        )
        assertFalse(424242L in labels)
    }

    @Test
    fun `bank transaction counts per document read the earliest invoice and sales invoice, distinct, summed`() {
        val (first, second, third) = List(3) { entry("10") }
        val header = write { AccountingTestRows.kassenbuchHeader(engine) }
        val incoming = write { AccountingTestRows.document(engine, filename = "eingang.pdf") }
        val outgoing = write { AccountingTestRows.document(engine, filename = "ausgang.pdf") }
        val both = write { AccountingTestRows.document(engine, filename = "beide.pdf") }
        val none = write { AccountingTestRows.document(engine, filename = "leer.pdf") }
        val earliest = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10", sourceDocumentId = incoming) }
        val later = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10", sourceDocumentId = incoming) }
        val sales = write { AccountingTestRows.salesInvoice(engine, grossTotal = "10", documentId = outgoing) }
        val laterSales = write { AccountingTestRows.salesInvoice(engine, grossTotal = "10", documentId = outgoing) }
        val bothInvoice = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "10", sourceDocumentId = both) }
        val bothSales = write { AccountingTestRows.salesInvoice(engine, grossTotal = "10", documentId = both) }
        write {
            allocations.create(bankTo(AllocationTargetKind.INVOICE, first, "1", invoiceId = earliest))
            // A split of one transaction across the same invoice counts once.
            allocations.create(bankTo(AllocationTargetKind.INVOICE, first, "1", invoiceId = earliest))
            allocations.create(bankTo(AllocationTargetKind.INVOICE, second, "1", invoiceId = earliest))
            // Not a bank transaction: not counted.
            allocations.create(
                bankTo(AllocationTargetKind.INVOICE, null, "1", invoiceId = earliest)
                    .copy(sourceKind = AllocationSourceKind.CASH_BOOK_ENTRY, kassenbuchHeaderId = header),
            )
            // Not the document's earliest invoice / sales invoice: not counted.
            allocations.create(bankTo(AllocationTargetKind.INVOICE, third, "1", invoiceId = later))
            allocations.create(bankTo(AllocationTargetKind.SALES_INVOICE, second, "1", salesInvoiceId = laterSales))
            allocations.create(bankTo(AllocationTargetKind.SALES_INVOICE, first, "1", salesInvoiceId = sales))
            allocations.create(bankTo(AllocationTargetKind.INVOICE, first, "1", invoiceId = bothInvoice))
            allocations.create(bankTo(AllocationTargetKind.SALES_INVOICE, second, "1", salesInvoiceId = bothSales))
        }

        assertEquals(
            mapOf(incoming to 2, outgoing to 1, both to 2),
            read { allocations.bankTransactionCountsByDocuments(listOf(incoming, outgoing, both, none)) },
        )
        assertTrue(read { allocations.bankTransactionCountsByDocuments(emptyList()) }.isEmpty())
    }

    @Test
    fun `telemetry counts group by matched_by and by signal, manual rows carry no signal`() {
        val entry = entry("100")
        write {
            allocations.create(bankTo(AllocationTargetKind.FEE, entry, "1"))
            allocations.create(bankTo(AllocationTargetKind.FEE, entry, "1"))
            allocations.create(
                bankTo(AllocationTargetKind.FEE, entry, "1").copy(matchedBy = AllocationMatchedBy.SUGGESTION_ACCEPTED, matchedSignal = "IBAN"),
            )
        }

        assertEquals(mapOf("MANUAL" to 2L, "SUGGESTION_ACCEPTED" to 1L), read { allocations.countByMatchedBy() })
        assertEquals(mapOf("IBAN" to 1L), read { allocations.countByMatchedSignal() })
    }

    @Test
    fun `the stub existence checks and delete answer by key`() {
        val bill = write { AccountingTestRows.keyStub(engine, "bill") }
        val header = write { AccountingTestRows.kassenbuchHeader(engine) }
        val entry = entry("1")
        val written = write { allocations.create(bankTo(AllocationTargetKind.FEE, entry, "1")) }

        assertTrue(read { allocations.billExists(bill) })
        assertFalse(read { allocations.billExists(bill + 1) })
        assertTrue(read { allocations.kassenbuchEntryExists(header) })
        assertFalse(read { allocations.kassenbuchEntryExists(header + 1) })
        assertTrue(write { allocations.delete(written.id) })
        assertFalse(write { allocations.delete(written.id) })
    }
}
