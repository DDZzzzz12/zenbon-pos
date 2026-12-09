package org.example.project.features.allocation

import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.matching.data.service.MatchSignal
import org.example.project.testutils.atStoredPrecision
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbBankTransaction
import org.example.project.testutils.seed.accounting.DbInvoice
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Every assertion reads in its **own** transaction: within one, the former Exposed identity map could serve
 * back the instance just written rather than what the column actually stored, so a column that
 * never persisted would still assert green.
 */
@Tag("testdb")
@DisplayName("payment_allocation and the two residual columns")
class PaymentAllocationTableTest : AccountingScopeTest() {
    @Test
    fun `an allocation persists with a bank-transaction source and an invoice target`() {
        val invoiceId = tx { newInvoice(BigDecimal("119.0000")).id }
        val transactionId = tx { newBankTransaction(BigDecimal("119.0000")).id }

        val allocationId =
            tx {
                alloc.insert(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION.name,
                    bankTransactionId = transactionId,
                    targetKind = AllocationTargetKind.INVOICE.name,
                    invoiceId = invoiceId,
                    amount = BigDecimal("119.0000"),
                    matchedBy = AllocationMatchedBy.MANUAL.name,
                    createdBy = "admin",
                )
            }

        tx {
            val reloaded = alloc.find(allocationId)!!
            assertEquals(AllocationSourceKind.BANK_TRANSACTION.name, reloaded.sourceKind)
            assertEquals(transactionId, reloaded.bankTransactionId)
            assertEquals(AllocationTargetKind.INVOICE.name, reloaded.targetKind)
            assertEquals(invoiceId, reloaded.invoiceId)
            assertEquals(0, BigDecimal("119.0000").compareTo(reloaded.amount))
            assertEquals("admin", reloaded.createdBy)
            assertNotNull(reloaded.createdAt, "createdAt must be filled by the column's clientDefault")

            // The other target columns: null on an INVOICE allocation, because exactly one of
            // them is ever set and the kind says which.
            assertNull(reloaded.contractInstalmentId)
            assertNull(reloaded.kassenbuchHeaderId)
            assertNull(reloaded.accountNo)
            assertNull(reloaded.ruleId)
        }
    }

    /** The cash-paid invoice: without a typed cash-book *source* it stays unpaid forever. */
    @Test
    fun `an allocation persists with a cash-book source and an invoice target`() {
        seed.admin()
        val invoiceId = tx { newInvoice(BigDecimal("42.5000")).id }
        val headerId = tx { alloc.newKassenbuchHeader(BigDecimal("42.5000")) }

        val allocationId =
            tx {
                alloc.insert(
                    sourceKind = AllocationSourceKind.CASH_BOOK_ENTRY.name,
                    kassenbuchHeaderId = headerId,
                    targetKind = AllocationTargetKind.INVOICE.name,
                    invoiceId = invoiceId,
                    amount = BigDecimal("42.5000"),
                    matchedBy = AllocationMatchedBy.MANUAL.name,
                )
            }

        tx {
            val reloaded = alloc.find(allocationId)!!
            assertEquals(AllocationSourceKind.CASH_BOOK_ENTRY.name, reloaded.sourceKind)
            assertEquals(headerId, reloaded.kassenbuchHeaderId)
            assertNull(reloaded.bankTransactionId)
            assertEquals(invoiceId, reloaded.invoiceId)
        }
    }

    /**
     * `matched_by` carries no DB default: how an allocation came about is never guessed, it is
     * stated by whoever wrote the row.
     */
    @Test
    fun `matchedBy is required, has no implicit default and round-trips`() {
        assertNull(
            db.sql.string(
                "SELECT column_default FROM information_schema.columns WHERE table_name = 'payment_allocation' AND column_name = 'matched_by'",
            ),
            "matched_by must have no default",
        )

        val transactionId = tx { newBankTransaction(BigDecimal("9.9900")).id }
        val allocationId =
            tx {
                alloc.insert(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION.name,
                    bankTransactionId = transactionId,
                    targetKind = AllocationTargetKind.FEE.name,
                    amount = BigDecimal("9.9900"),
                    accountNo = "6855",
                    bookingText = "Kontoführungsgebühr",
                    matchedBy = AllocationMatchedBy.SUGGESTION_ACCEPTED.name,
                    confidence = BigDecimal("0.8750"),
                )
            }

        tx {
            val reloaded = alloc.find(allocationId)!!
            assertEquals(AllocationMatchedBy.SUGGESTION_ACCEPTED.name, reloaded.matchedBy)
            assertEquals(AllocationTargetKind.FEE.name, reloaded.targetKind)
            assertEquals("6855", reloaded.accountNo)
            assertEquals("Kontoführungsgebühr", reloaded.bookingText)
            assertEquals(0, BigDecimal("0.8750").compareTo(reloaded.confidence!!))
            assertNull(reloaded.invoiceId)
        }
    }

    /**
     * `open_amount` is nullable and starts null on a freshly written row — this slice adds the
     * column only; [org.example.project.features.allocation.data.service.AllocationWriter] fills it.
     * Null is "no residual known yet", distinct from zero, which means settled.
     */
    @Test
    fun `openAmount is nullable and starts null on both invoice and bank_statement_transaction`() {
        val invoiceId = tx { newInvoice(BigDecimal("119.0000")).id }
        val transactionId = tx { newBankTransaction(BigDecimal("119.0000")).id }

        tx {
            assertNull(fx.invoices.findById(invoiceId)!!.openAmount)
            assertNull(fx.transactions.findById(transactionId)!!.openAmount)
        }

        tx {
            fx.invoices.update(invoiceId) { openAmount = BigDecimal("19.0000") }
            fx.transactions.update(transactionId) { openAmount = BigDecimal.ZERO }
        }

        tx {
            assertEquals(0, BigDecimal("19.0000").compareTo(fx.invoices.findById(invoiceId)!!.openAmount!!))
            assertEquals(0, BigDecimal.ZERO.compareTo(fx.transactions.findById(transactionId)!!.openAmount!!))
        }
    }

    /**
     * `matched_signal` is what makes `matched_by` answer a useful question: not "are suggestions
     * used" but "which of the seven signals earn their place". Null on a manual allocation, and
     * `rule_id`/`confidence` stay reserved rather than being overloaded with it.
     */
    @Test
    fun `matchedSignal is nullable, starts null and round-trips`() {
        val transactionId = tx { newBankTransaction(BigDecimal("119.0000")).id }
        val allocationId =
            tx {
                alloc.insert(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION.name,
                    bankTransactionId = transactionId,
                    targetKind = AllocationTargetKind.FEE.name,
                    amount = BigDecimal("119.0000"),
                    matchedBy = AllocationMatchedBy.MANUAL.name,
                )
            }

        tx {
            val reloaded = alloc.find(allocationId)!!
            assertNull(reloaded.matchedSignal, "a manual allocation claims no signal")
            assertNull(reloaded.ruleId, "rule_id stays reserved for a future auto-rule engine")
        }

        tx {
            alloc.setMatchedSignal(allocationId, MatchSignal.STRUCTURED_REFERENCE.name)
        }

        tx {
            assertEquals(
                MatchSignal.STRUCTURED_REFERENCE.name,
                alloc.find(allocationId)!!.matchedSignal,
            )
        }
    }

    /**
     * The marker exists so a human's later decision survives. Voiding looks naturally idempotent —
     * after one sweep the original has no allocations — but an operator may decide the *return* was
     * the error and re-allocate by hand, and without this column the next sweep would undo their
     * work again, silently, forever.
     */
    @Test
    fun `reversalProcessedAt is nullable, starts null and round-trips`() {
        val transactionId = tx { newBankTransaction(BigDecimal("119.0000")).id }

        tx {
            assertNull(
                fx.transactions.findById(transactionId)!!.reversalProcessedAt,
                "an entry the sweep has never looked at is unstamped",
            )
        }

        // atStoredPrecision: the column holds microseconds, the Linux clock offers nanoseconds.
        val stampedAt = currentTimeStamp().atStoredPrecision()
        tx { fx.transactions.update(transactionId) { reversalProcessedAt = stampedAt } }

        tx {
            assertEquals(stampedAt, fx.transactions.findById(transactionId)!!.reversalProcessedAt)
        }
    }

    private fun newInvoice(gross: BigDecimal): DbInvoice =
        fx.invoices.insert {
            invoiceNumber = "RE-2026-0001"
            taxInclusiveTotal = gross
            createdAt = currentTimeStamp()
        }

    private fun newBankTransaction(value: BigDecimal): DbBankTransaction {
        val statement =
            fx.statements.insert {
                accountIban = "DE89370400440532013000"
                createdAt = currentTimeStamp()
            }
        return fx.transactions.insert {
            this.statementId = statement.id
            bookingDate = currentTimeStamp()
            valueDate = currentTimeStamp()
            amount = value
            creditDebit = "DEBIT"
        }
    }
}
