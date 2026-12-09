package org.example.project.features.matching

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.matching.data.service.ReversalProcessor
import org.example.project.features.scheduler.data.service.executors.ReversalJobExecutor
import org.example.project.features.scheduler.domain.service.ScheduledJobExecutor
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbBankAccount
import org.example.project.testutils.seed.accounting.DbBankTransaction
import org.example.project.testutils.seed.accounting.OWN_ACCOUNT_IBAN
import org.example.project.testutils.seed.transactionAuditService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The nightly wrapper around [ReversalProcessor]. What it owes the scheduler is its own transaction
 * and a truthful count — including a zero on the second night, once the reversals have been
 * concluded on.
 */
@Tag("testdb")
@DisplayName("Reversal sweep job")
class ReversalJobExecutorTest : AccountingScopeTest() {
    private val repository by lazy { repository<AllocationRepository>() }
    private val executor by lazy {
        ReversalJobExecutor(
            ReversalProcessor(repository<AllocationWriter>(), repository<BankStatementRecordRepository>()),
            seed.transactionAuditService(Json),
            repository<Transactor>(),
            repository<DatabaseEngine>().writeLock,
        )
    }

    @Test
    fun `it is the executor for the reversal sweep job type`() {
        assertEquals(ScheduledJobType.REVERSAL_SWEEP, executor.type)
    }

    /**
     * The engine collects executors with `getAll<ScheduledJobExecutor>()`, which only sees
     * definitions bound to that interface under distinct qualifiers — a plain `singleOf` would
     * compile, run, and never be handed to the scheduler. This asserts the real DI graph.
     */
    @Test
    fun `the scheduler engine collects it`() {
        withApp {
            val collected = GlobalContext.get().getAll<ScheduledJobExecutor>().map { it.type }
            assertTrue(
                ScheduledJobType.REVERSAL_SWEEP in collected,
                "the sweep must be reachable via getAll, otherwise it silently never runs: $collected",
            )
        }
    }

    /** The executor opens its own transaction, so a bare call must not need one around it. */
    @Test
    fun `it opens its own transaction and reports what it voided, then zero on the next night`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("100.0000")).id }
        val originalId = tx { debit(BigDecimal("100.0000"), day = 10, endToEndId = "E2E-1").id }
        tx { allocate(originalId, invoiceId, BigDecimal("100.0000")) }
        val reversalId =
            tx {
                credit(BigDecimal("100.0000"), day = 12, endToEndId = "E2E-1", reversal = true).id
            }

        val first = runBlocking { executor.execute("{}") }
        val second = runBlocking { executor.execute("{}") }

        assertTrue(first.contains("1"), "the one allocation of the reversed entry was voided, reported: $first")
        assertTrue(second.contains("0"), "the reversal has already been concluded on: $second")
        tx {
            assertNotNull(fx.transactions.findById(reversalId)!!.reversalProcessedAt)
            assertEquals(
                0,
                BigDecimal("100.0000").compareTo(fx.invoices.findById(invoiceId)!!.openAmount),
                "the invoice is open again",
            )
        }
    }

    /**
     * T5-9: a Rücklastschrift used to delete an operator's allocation with nothing on record but the
     * run's one-line count. Each voided allocation now leaves an audit row naming the invoice that
     * is open again and the reversal that caused it — and only one: the second night voids nothing.
     */
    @Test
    fun `every voided allocation leaves one audit row naming the reversal and the re-opened target`() {
        val invoiceId = tx { alloc.newInvoice(BigDecimal("80.0000")).id }
        val originalId = tx { debit(BigDecimal("80.0000"), day = 10, endToEndId = "E2E-AUDIT").id }
        val allocationId = tx { allocate(originalId, invoiceId, BigDecimal("80.0000")).id }
        val reversalId =
            tx {
                credit(BigDecimal("80.0000"), day = 12, endToEndId = "E2E-AUDIT", reversal = true).id
            }

        runBlocking { executor.execute("{}") }
        runBlocking { executor.execute("{}") }

        tx {
            val rows =
                db.sql.rows(
                    "SELECT * FROM transaction_audit_log WHERE operation = ?",
                    TransactionAuditDto.TransactionOperation.VOID_RETURNED_DEBIT_ALLOCATION.name,
                )
            assertEquals(1, rows.size, "exactly one row for the one voided allocation, none on the quiet night")
            val row = rows.single()
            assertEquals("payment_allocation", row["entity_type"] as String?)
            assertEquals(allocationId.toString(), row["entity_id"] as String?)
            assertEquals("SYSTEM", row["employee_id"] as String?)
            assertEquals("INVOICE $invoiceId", row["entity_name"] as String?)
            val reason = requireNotNull(row["reason"] as String?)
            assertTrue(reversalId.toString() in reason && originalId.toString() in reason, reason)
        }
    }

    private fun allocate(
        transactionId: Long,
        invoiceId: Long,
        amount: BigDecimal,
    ) = repository<AllocationWriter>().allocate(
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
        endToEndId: String?,
    ): DbBankTransaction = entry(amount, day, "DEBIT", endToEndId, reversal = false)

    private fun credit(
        amount: BigDecimal,
        day: Int,
        endToEndId: String?,
        reversal: Boolean,
    ): DbBankTransaction = entry(amount, day, "CREDIT", endToEndId, reversal)

    private fun entry(
        amount: BigDecimal,
        day: Int,
        creditDebit: String,
        endToEndId: String?,
        reversal: Boolean,
    ): DbBankTransaction {
        val statement =
            fx.statements.insert {
                accountIban = OWN_ACCOUNT_IBAN
                this.bankAccountId = ownAccount().id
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

    private companion object {
        const val OWN_ACCOUNT_IBAN = "DE89370400440532013000"
    }
}
