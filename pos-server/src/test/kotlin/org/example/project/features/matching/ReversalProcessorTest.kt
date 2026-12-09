package org.example.project.features.matching

import kotlinx.datetime.LocalDateTime
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.matching.data.service.ReversalProcessor
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbBankAccount
import org.example.project.testutils.seed.accounting.DbBankTransaction
import org.example.project.testutils.seed.accounting.OWN_ACCOUNT_IBAN
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The sweep that stops a returned direct debit from leaving its invoice marked paid.
 *
 * Residuals are asserted as **amounts**, not row counts: what an operator sees is an open-item list,
 * and an allocation row that vanished without the residual going back up would still show the
 * invoice as settled.
 *
 * Every assertion reads in its own transaction — within one, the former Exposed identity map could serve back
 * the instance just written rather than what the column actually stored.
 */
@Tag("testdb")
@DisplayName("Reversal processor")
class ReversalProcessorTest : AccountingScopeTest() {
    private val repository by lazy { repository<AllocationRepository>() }
    private val processor by lazy { ReversalProcessor(repository<AllocationWriter>(), repository<BankStatementRecordRepository>()) }

    @Test
    fun `a paired reversal voids every allocation of the entry it reverses and both residuals go back up`() {
        val invoiceA = tx { alloc.newInvoice(BigDecimal("100.0000"), "RE-A").id }
        val invoiceB = tx { alloc.newInvoice(BigDecimal("50.0000"), "RE-B").id }
        val originalId = tx { debit(BigDecimal("150.0000"), day = 10, endToEndId = "E2E-1").id }

        tx {
            allocate(originalId, invoiceA, BigDecimal("100.0000"))
            allocate(originalId, invoiceB, BigDecimal("50.0000"))
        }
        tx {
            assertResidual("0.0000", fx.invoices.findById(invoiceA)!!.openAmount)
            assertResidual("0.0000", fx.invoices.findById(invoiceB)!!.openAmount)
        }

        tx { credit(BigDecimal("150.0000"), day = 12, endToEndId = "E2E-1", reversal = true) }

        assertEquals(2, tx { processor.sweep() }, "both allocations of the reversed entry are voided")

        tx {
            assertResidual("100.0000", fx.invoices.findById(invoiceA)!!.openAmount, "the invoice is open again")
            assertResidual("50.0000", fx.invoices.findById(invoiceB)!!.openAmount, "the invoice is open again")
            assertResidual(
                "150.0000",
                fx.transactions.findById(originalId)!!.openAmount,
                "the money is unassigned again, so the entry returns to the queue",
            )
        }
    }

    @Test
    fun `a swept reversal is stamped`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val originalId = tx { debit(BigDecimal("100.0000"), day = 10, endToEndId = "E2E-1").id }
        tx { allocate(originalId, invoiceId, BigDecimal("100.0000")) }
        val reversalId =
            tx { credit(BigDecimal("100.0000"), day = 12, endToEndId = "E2E-1", reversal = true).id }

        tx { processor.sweep() }

        tx {
            assertNotNull(fx.transactions.findById(reversalId)!!.reversalProcessedAt)
        }
    }

    /**
     * The case the marker exists for. An operator may decide the *return* was itself the error and
     * re-allocate the original by hand; the next sweep must not undo their work.
     */
    @Test
    fun `a second sweep voids nothing and an allocation made by hand afterwards survives`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val originalId = tx { debit(BigDecimal("100.0000"), day = 10, endToEndId = "E2E-1").id }
        tx { allocate(originalId, invoiceId, BigDecimal("100.0000")) }
        tx { credit(BigDecimal("100.0000"), day = 12, endToEndId = "E2E-1", reversal = true) }

        assertEquals(1, tx { processor.sweep() })

        // The operator disagrees with the return and re-allocates by hand.
        val handMadeId =
            tx { allocate(originalId, invoiceId, BigDecimal("100.0000")).id }

        assertEquals(0, tx { processor.sweep() }, "the reversal has already been concluded on")

        tx {
            assertNotNull(
                alloc.find(handMadeId),
                "the operator's later decision survives; without the marker it would be undone every night",
            )
            assertResidual("0.0000", fx.invoices.findById(invoiceId)!!.openAmount, "the invoice is paid again")
        }
    }

    /**
     * No pairing means no voiding — and the sweep still records that it has looked. Re-deciding the
     * same reversal every night would never reach a different answer.
     */
    @Test
    fun `a reversal that pairs with nothing voids nothing and is still stamped`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val originalId = tx { debit(BigDecimal("100.0000"), day = 10, endToEndId = "E2E-1").id }
        tx { allocate(originalId, invoiceId, BigDecimal("100.0000")) }

        val reversalId =
            tx {
                credit(BigDecimal("77.0000"), day = 12, endToEndId = "E2E-UNKNOWN", reversal = true).id
            }

        assertEquals(0, tx { processor.sweep() })

        tx {
            assertNotNull(
                fx.transactions.findById(reversalId)!!.reversalProcessedAt,
                "the sweep has looked and found nothing, which is a conclusion rather than a failure",
            )
            assertResidual("0.0000", fx.invoices.findById(invoiceId)!!.openAmount, "nothing was un-paid")
        }
    }

    /**
     * 5a's eligibility rule, reused: an unresolved statement has no account, therefore no shop, so
     * nothing that depends on one can be evaluated. It is left **unstamped** so the sweep picks it
     * up once an operator resolves the statement.
     */
    @Test
    fun `a reversal on a statement with no bank account is skipped entirely`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val originalId = tx { debit(BigDecimal("100.0000"), day = 10, endToEndId = "E2E-1").id }
        tx { allocate(originalId, invoiceId, BigDecimal("100.0000")) }

        val reversalId =
            tx {
                credit(
                    BigDecimal("100.0000"),
                    day = 12,
                    endToEndId = "E2E-1",
                    reversal = true,
                    resolved = false,
                ).id
            }

        assertEquals(0, tx { processor.sweep() })

        tx {
            assertNull(
                fx.transactions.findById(reversalId)!!.reversalProcessedAt,
                "unstamped, so the sweep picks it up once the statement is resolved to an account",
            )
            assertResidual("0.0000", fx.invoices.findById(invoiceId)!!.openAmount)
        }
    }

    private fun allocate(
        transactionId: Long,
        invoiceId: Long,
        amount: BigDecimal,
    ): PaymentAllocationRecord =
        repository<AllocationWriter>().allocate(
            NewAllocation(
                sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                targetKind = AllocationTargetKind.INVOICE,
                amount = amount,
                matchedBy = AllocationMatchedBy.MANUAL,
                bankTransactionId = transactionId,
                invoiceId = invoiceId,
            ),
        )

    private fun debit(
        amount: BigDecimal,
        day: Int,
        endToEndId: String? = null,
    ): DbBankTransaction = entry(amount, day, "DEBIT", endToEndId, reversal = false, resolved = true)

    private fun credit(
        amount: BigDecimal,
        day: Int,
        endToEndId: String? = null,
        reversal: Boolean = false,
        resolved: Boolean = true,
    ): DbBankTransaction = entry(amount, day, "CREDIT", endToEndId, reversal, resolved)

    private fun entry(
        amount: BigDecimal,
        day: Int,
        creditDebit: String,
        endToEndId: String?,
        reversal: Boolean,
        resolved: Boolean,
    ): DbBankTransaction {
        val statement =
            fx.statements.insert {
                accountIban = OWN_ACCOUNT_IBAN
                if (resolved) this.bankAccountId = ownAccount().id
                createdAt = currentTimeStamp()
            }
        val on = LocalDateTime(2026, 3, day, 0, 0)
        return fx.transactions.insert {
            this.statementId = statement.id
            bookingDate = on
            valueDate = on
            this.amount = amount
            this.creditDebit = creditDebit
            this.endToEndId = endToEndId
            counterpartyIban = "DE02120300000000202051"
            reversalIndicator = reversal
        }
    }

    private fun ownAccount(): DbBankAccount =
        fx.bankAccounts.find("iban" to OWN_ACCOUNT_IBAN).firstOrNull()
            ?: fx.bankAccounts.insert {
                this.shopId = seededShopId
                iban = OWN_ACCOUNT_IBAN
                bankName = "Sparkasse"
                createdAt = currentTimeStamp()
            }

    private fun assertResidual(
        expected: String,
        actual: BigDecimal?,
        message: String? = null,
    ) {
        assertNotNull(actual, message ?: "the residual must have been computed")
        assertEquals(0, BigDecimal(expected).compareTo(actual), "$message: expected $expected but was $actual")
    }

    private companion object {
        const val OWN_ACCOUNT_IBAN = "DE89370400440532013000"
    }
}
