package org.example.project.features.allocation

import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.data.service.residualOf
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.testutils.seed.accounting.bankTransaction
import org.example.project.testutils.seed.accounting.instalment
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The drift guard, and the reason `open_amount` is allowed to be a persisted derivation at all.
 *
 * This is **not** a second copy of `AllocationWriterTest`. That one proves the writer is right for
 * the cases it was handed; this one runs an arbitrary mixed sequence, then recomputes *every*
 * residual in the database from the allocation rows themselves — through the DSL, not through the
 * repository the writer used — and asserts the stored value matches. Stored state going quietly
 * wrong over a sequence of edits is what actually degrades in production; nothing else here catches
 * it.
 */
@Tag("testdb")
@DisplayName("every stored residual still equals a from-scratch recomputation")
class ResidualInvariantTest : AccountingScopeTest() {
    private val writer by lazy { repository<AllocationWriter>() }

    @Test
    fun `a mixed batch of allocations leaves no residual drifted`() {
        seed.admin()
        val ids = tx { seedFixtures() }

        // A deliberately untidy sequence: a split invoice, a full settlement, a document-less
        // fee, a cash-paid invoice whose amount_due differs from its gross, and one undo.
        tx { writer.allocate(bankToInvoice(ids.tx1, ids.invoiceA, BigDecimal("40.00"))) }
        tx { writer.allocate(bankToInvoice(ids.tx1, ids.invoiceA, BigDecimal("60.00"))) }
        val undone =
            tx {
                writer.allocate(bankToInvoice(ids.tx2, ids.invoiceB, BigDecimal("250.00"))).id
            }
        tx {
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                    targetKind = AllocationTargetKind.FEE,
                    amount = BigDecimal("15.00"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    bankTransactionId = ids.tx3,
                    accountNo = "6855",
                    bookingText = "Kontoführungsgebühr",
                ),
            )
        }
        tx {
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.CASH_BOOK_ENTRY,
                    targetKind = AllocationTargetKind.INVOICE,
                    amount = BigDecimal("55.00"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    kassenbuchHeaderId = ids.cashHeader,
                    invoiceId = ids.invoiceC,
                ),
            )
        }
        tx {
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                    targetKind = AllocationTargetKind.CONTRACT_INSTALMENT,
                    amount = BigDecimal("70.00"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    bankTransactionId = ids.tx3,
                    contractInstalmentId = ids.instalment,
                ),
            )
        }
        tx { writer.remove(undone) }

        tx { assertNoResidualHasDrifted() }
    }

    /**
     * Recomputes both residuals for every row from the allocation table and compares with what is
     * stored. Reads the amounts with plain SQL so a bug in the repository's sums cannot make the
     * comparison agree with itself.
     */
    private fun assertNoResidualHasDrifted() {
        var compared = 0

        fx.invoices.all().forEach { invoice ->
            val expected =
                residualOf(
                    invoice.amountDue ?: invoice.taxInclusiveTotal,
                    amountsFor("invoice_id", invoice.id),
                )
            assertEquals(expected, invoice.openAmount, "invoice ${invoice.id} residual drifted")
            compared++
        }

        fx.transactions.all().forEach { bankTransaction ->
            val expected =
                residualOf(
                    bankTransaction.amount,
                    amountsFor("bank_transaction_id", bankTransaction.id),
                )
            assertEquals(expected, bankTransaction.openAmount, "transaction ${bankTransaction.id} residual drifted")
            compared++
        }

        fx.instalments.all().forEach { instalment ->
            val expected =
                residualOf(
                    instalment.expectedAmount,
                    amountsFor("contract_instalment_id", instalment.id),
                )
            assertEquals(expected, instalment.openAmount, "instalment ${instalment.id} residual drifted")
            compared++
        }

        // Without this the whole assertion would pass vacuously on an empty database.
        assertEquals(
            7,
            compared,
            "the batch must have touched three invoices, three transactions and one instalment",
        )
        assertTrue(
            alloc.count() == 5L,
            "five allocations must survive the removal",
        )
    }

    private fun amountsFor(
        column: String,
        id: Long,
    ): List<BigDecimal> = db.sql.rows("SELECT amount FROM payment_allocation WHERE $column = ?", id).map { it.getValue("amount") as BigDecimal }

    private fun seedFixtures(): Fixtures =
        Fixtures(
            invoiceA = alloc.newInvoice(BigDecimal("100.0000"), "RE-A").id,
            invoiceB = alloc.newInvoice(BigDecimal("250.0000"), "RE-B").id,
            invoiceC =
                alloc
                    .newInvoiceWithAmountDue(BigDecimal("60.0000"), BigDecimal("55.0000"), "RE-C")
                    .id,
            tx1 = alloc.newBankTransaction(BigDecimal("100.0000")).id,
            tx2 = alloc.newBankTransaction(BigDecimal("250.0000")).id,
            tx3 = alloc.newBankTransaction(BigDecimal("40.0000")).id,
            cashHeader = alloc.newKassenbuchHeader(BigDecimal("55.0000")),
            instalment = alloc.newInstalment(BigDecimal("120.0000")).id,
        )

    private fun bankToInvoice(
        transactionId: Long,
        invoiceId: Long,
        amount: BigDecimal,
    ) = NewAllocation(
        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
        targetKind = AllocationTargetKind.INVOICE,
        amount = amount,
        matchedBy = AllocationMatchedBy.MANUAL,
        bankTransactionId = transactionId,
        invoiceId = invoiceId,
    )

    private data class Fixtures(
        val invoiceA: Long,
        val invoiceB: Long,
        val invoiceC: Long,
        val tx1: Long,
        val tx2: Long,
        val tx3: Long,
        val cashHeader: Long,
        val instalment: Long,
    )
}
