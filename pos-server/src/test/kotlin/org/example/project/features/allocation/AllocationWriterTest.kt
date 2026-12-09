package org.example.project.features.allocation

import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.allocation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The writer's contract: an allocation and the residuals it changes are written together.
 *
 * Every assertion reads in its **own** transaction — within one, the former Exposed identity map could serve
 * back the instance just written rather than what the column actually stored.
 */
@Tag("testdb")
@DisplayName("AllocationWriter writes an allocation and both residuals")
class AllocationWriterTest : AccountingScopeTest() {
    private val writer by lazy { repository<AllocationWriter>() }

    @Test
    fun `allocating part of a transaction to an invoice reduces both residuals`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val transactionId = tx { alloc.newBankTransaction(BigDecimal("100.0000")).id }

        tx {
            writer.allocate(bankToInvoice(transactionId, invoiceId, BigDecimal("40.00")))
        }

        tx {
            assertResidual("60.0000", fx.invoices.findById(invoiceId)!!.openAmount)
            assertResidual("60.0000", fx.transactions.findById(transactionId)!!.openAmount)
        }
    }

    /** The split case: one invoice settled out of two different transactions. */
    @Test
    fun `two allocations from two transactions both reduce the same invoice`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val firstId = tx { alloc.newBankTransaction(BigDecimal("70.0000")).id }
        val secondId = tx { alloc.newBankTransaction(BigDecimal("30.0000")).id }

        tx { writer.allocate(bankToInvoice(firstId, invoiceId, BigDecimal("70.00"))) }
        tx { writer.allocate(bankToInvoice(secondId, invoiceId, BigDecimal("30.00"))) }

        tx {
            assertResidual("0.0000", fx.invoices.findById(invoiceId)!!.openAmount)
            assertResidual("0.0000", fx.transactions.findById(firstId)!!.openAmount)
            assertResidual("0.0000", fx.transactions.findById(secondId)!!.openAmount)
        }
    }

    /**
     * The invoice paid out of the till. Without a typed cash-book *source* it would stay open
     * forever, because no bank transaction will ever reference it.
     */
    @Test
    fun `a cash-book source reduces an invoice residual exactly as a bank transaction does`() {
        seed.admin()
        val invoiceId = tx { alloc.newInvoice(BigDecimal("42.5000")).id }
        val headerId = tx { alloc.newKassenbuchHeader(BigDecimal("42.5000")) }

        tx {
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.CASH_BOOK_ENTRY,
                    targetKind = AllocationTargetKind.INVOICE,
                    amount = BigDecimal("42.50"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    kassenbuchHeaderId = headerId,
                    invoiceId = invoiceId,
                ),
            )
        }

        tx {
            assertResidual("0.0000", fx.invoices.findById(invoiceId)!!.openAmount)
        }
    }

    @Test
    fun `removing an allocation restores both residuals`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val transactionId = tx { alloc.newBankTransaction(BigDecimal("100.0000")).id }

        val allocationId =
            tx {
                writer.allocate(bankToInvoice(transactionId, invoiceId, BigDecimal("40.00"))).id
            }

        tx { writer.remove(allocationId) }

        tx {
            assertResidual("100.0000", fx.invoices.findById(invoiceId)!!.openAmount)
            assertResidual("100.0000", fx.transactions.findById(transactionId)!!.openAmount)
        }
    }

    /** A bank fee has no document behind it, but the money still left the account. */
    @Test
    fun `a target with no residual still reduces the source transaction`() {
        val transactionId = tx { alloc.newBankTransaction(BigDecimal("9.9900")).id }

        tx {
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                    targetKind = AllocationTargetKind.FEE,
                    amount = BigDecimal("9.99"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    bankTransactionId = transactionId,
                    accountNo = "6855",
                    bookingText = "Kontoführungsgebühr",
                ),
            )
        }

        tx {
            assertResidual("0.0000", fx.transactions.findById(transactionId)!!.openAmount)
        }
    }

    /**
     * A source id that does not match the declared kind is rejected up front. Writing the row anyway
     * would leave an allocation whose money came from nowhere, and a residual nobody recomputes.
     */
    @Test
    fun `a source kind without its id is rejected before anything is written`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }

        tx {
            assertFailsWith<IllegalArgumentException> {
                writer.allocate(
                    NewAllocation(
                        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                        targetKind = AllocationTargetKind.INVOICE,
                        amount = BigDecimal("40.00"),
                        matchedBy = AllocationMatchedBy.MANUAL,
                        invoiceId = invoiceId,
                    ),
                )
            }
        }

        tx {
            assertNull(fx.invoices.findById(invoiceId)!!.openAmount, "nothing may be written for a rejected allocation")
        }
    }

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

    /** `BigDecimal.equals` is scale-sensitive, and the residual's scale is pinned by the calculator. */
    private fun assertResidual(
        expected: String,
        actual: BigDecimal?,
    ) = assertEquals(BigDecimal(expected), actual)
}
