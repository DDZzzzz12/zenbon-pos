package org.example.project.features.allocation

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.allocation.AllocationDto
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.allocation.domain.service.AllocationService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.testutils.seed.accounting.bankTransaction
import org.example.project.testutils.seed.accounting.fx
import org.example.project.testutils.seed.accounting.instalment
import org.example.project.testutils.seed.accounting.salesInvoice
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * An allocation and its reversal, end to end through the production service, for each of the three
 * residual-carrying targets (Eingangsrechnung, Ausgangsrechnung, Vertragsrate): the residual strings
 * the editor receives, the stored residuals, their exact restoration on reversal, the audit row the
 * reversal leaves, and a batch over the source's headroom writing nothing.
 *
 * Characterises the allocation path before it moves onto records. The service comes from Koin, the
 * rows are table inserts and every stored value is read in a fresh transaction, so the move cannot
 * change this file.
 */
@DisplayName("Allocation round trip — characterisation")
@Tag("testdb")
class AllocationRoundTripCharacterisationTest {
    private lateinit var db: TestDbScope

    private data class Ids(
        val bankTransaction: Long,
        val invoice: Long,
        val salesInvoice: Long,
        val instalment: Long,
        val manager: String,
    )

    private fun service(): AllocationService = GlobalContext.get().get()

    private fun scenario(check: (Ids) -> Unit) =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
            it.seed.manager()
        }) { _, _ -> check(seed()) }

    private fun bankRequest(
        ids: Ids,
        targetKind: String,
        amount: String,
    ) = AllocationDto.CreateRequestDto(
        sourceKind = "BANK_TRANSACTION",
        targetKind = targetKind,
        amount = amount,
        bankTransactionId = ids.bankTransaction,
        invoiceId = ids.invoice.takeIf { targetKind == "INVOICE" },
        salesInvoiceId = ids.salesInvoice.takeIf { targetKind == "SALES_INVOICE" },
        contractInstalmentId = ids.instalment.takeIf { targetKind == "CONTRACT_INSTALMENT" },
    )

    private fun openAmount(
        table: String,
        id: Long,
    ): BigDecimal? = db.sql.rows("SELECT open_amount FROM $table WHERE id = ?", id).single()["open_amount"] as BigDecimal?

    private fun bankOpen(ids: Ids) = openAmount("bank_statement_transaction", ids.bankTransaction)

    private fun invoiceOpen(ids: Ids) = openAmount("invoice", ids.invoice)

    private fun salesInvoiceOpen(ids: Ids) = openAmount("sales_invoice", ids.salesInvoice)

    private fun instalmentOpen(ids: Ids) = openAmount("contract_instalment", ids.instalment)

    private fun assertAmount(
        expected: String,
        actual: BigDecimal?,
        what: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$what: expected $expected, was $actual")

    private fun allocationCount(): Long = db.sql.long("SELECT COUNT(*) FROM payment_allocation")

    @Test
    fun `allocating to each target returns and stores both residuals, and reversing restores them exactly`() =
        scenario { ids ->
            val toInvoice = runBlocking { service().create(bankRequest(ids, "INVOICE", "80.0050"), "tester") }
            assertEquals("419.9950", toInvoice.sourceOpenAmount)
            assertEquals("19.9950", toInvoice.targetOpenAmount)

            val toSalesInvoice = runBlocking { service().create(bankRequest(ids, "SALES_INVOICE", "119.00"), "tester") }
            assertEquals("300.9950", toSalesInvoice.sourceOpenAmount)
            assertEquals("0.0000", toSalesInvoice.targetOpenAmount)

            val toInstalment = runBlocking { service().create(bankRequest(ids, "CONTRACT_INSTALMENT", "50.00"), "tester") }
            assertEquals("250.9950", toInstalment.sourceOpenAmount)
            assertEquals("30.0000", toInstalment.targetOpenAmount)

            assertAmount("250.9950", bankOpen(ids), "stored bank residual")
            assertAmount("19.9950", invoiceOpen(ids), "stored invoice residual")
            assertAmount("0", salesInvoiceOpen(ids), "stored sales-invoice residual")
            assertAmount("30", instalmentOpen(ids), "stored instalment residual")

            runBlocking { service().reverse(toSalesInvoice.allocation.id, ids.manager) }
            assertAmount("369.9950", bankOpen(ids), "bank residual after the sales-invoice reversal")
            assertAmount("119", salesInvoiceOpen(ids), "sales-invoice residual restored")

            runBlocking { service().reverse(toInvoice.allocation.id, ids.manager) }
            runBlocking { service().reverse(toInstalment.allocation.id, ids.manager) }
            assertAmount("500", bankOpen(ids), "bank residual restored")
            assertAmount("100.0000", invoiceOpen(ids), "invoice residual restored")
            assertAmount("80", instalmentOpen(ids), "instalment residual restored")
            assertEquals(0, allocationCount(), "every allocation row is gone")

            val audits =
                db
                    .transactionAuditRows()
                    .filter { it.operation == "REVERSE_ALLOCATION" }
                    .sortedBy { it.entityId!!.toLong() }
            assertEquals(
                listOf(
                    Triple(
                        toInvoice.allocation.id.toString(),
                        "BANK_TRANSACTION ${ids.bankTransaction} -> INVOICE ${ids.invoice}: 80.0050",
                        // The audit column holds two decimals: the four-decimal amount is rounded there, today.
                        "80.01",
                    ),
                    Triple(
                        toSalesInvoice.allocation.id.toString(),
                        "BANK_TRANSACTION ${ids.bankTransaction} -> SALES_INVOICE ${ids.salesInvoice}: 119.0000",
                        "119.00",
                    ),
                    Triple(
                        toInstalment.allocation.id.toString(),
                        "BANK_TRANSACTION ${ids.bankTransaction} -> CONTRACT_INSTALMENT ${ids.instalment}: 50.0000",
                        "50.00",
                    ),
                ),
                audits.map { Triple(it.entityId, it.entityName, it.amountImpact?.toPlainString()) },
            )
            audits.forEach {
                assertEquals("PAYMENT_ALLOCATION", it.entityType)
                assertEquals(ids.manager, it.employeeId)
            }
        }

    @Test
    fun `a batch whose sum exceeds the source is refused with nothing written`() =
        scenario { ids ->
            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        service().createAll(
                            listOf(
                                bankRequest(ids, "INVOICE", "100.00"),
                                bankRequest(ids, "SALES_INVOICE", "119.00"),
                                bankRequest(ids, "CONTRACT_INSTALMENT", "281.0001"),
                            ),
                            "tester",
                        )
                    }
                }
            assertEquals(PosErrorCode.ALLOCATION_EXCEEDS_SOURCE, error.code)
            assertEquals(0, allocationCount(), "no allocation row is written")
            assertEquals(null, bankOpen(ids), "the bank residual is untouched")
            assertEquals(null, invoiceOpen(ids), "the invoice residual is untouched")
            assertAmount("119", salesInvoiceOpen(ids), "the sales-invoice residual is untouched")
            assertEquals(null, instalmentOpen(ids), "the instalment residual is untouched")
        }

    /** A €500 payment on a resolved statement, and one of each target, all by table insert. */
    private fun seed(): Ids =
        db.seed.write {
            val shopId = db.fx.firstShopId()
            val manager = db.fx.employeeId("manager").toString()
            val now = LocalDateTime(2026, 8, 13, 10, 0)

            val account =
                db.fx.bankAccounts
                    .insert {
                        this.shopId = shopId
                        this.iban = "DE89370400440532013000"
                        this.bankName = "Sparkasse"
                    }.id
            val statement =
                db.fx.statements
                    .insert {
                        this.accountIban = "DE89370400440532013000"
                        this.bankAccountId = account
                        this.createdAt = now
                    }.id
            val bankTransaction =
                db.fx.transactions
                    .insert {
                        this.statementId = statement
                        this.bookingDate = now
                        this.valueDate = now
                        this.amount = BigDecimal("500.0000")
                        this.creditDebit = "DEBIT"
                        this.counterpartyName = "Metro AG"
                    }.id
            val invoice =
                db.fx.invoices
                    .insert {
                        this.invoiceNumber = "ER-2026-0001"
                        this.taxInclusiveTotal = BigDecimal("100.0000")
                        this.issueDate = now
                        this.createdAt = now
                    }.id
            val salesInvoice =
                db.fx.salesInvoices
                    .insert {
                        this.shopId = shopId
                        this.revenueOrigin = RevenueOrigin.STANDALONE
                        this.status = SalesInvoiceStatus.ISSUED
                        this.invoiceNumber = "RG-2026-00001"
                        this.buyerName = "Musterfirma GmbH"
                        this.issueDate = now
                        this.serviceDate = now
                        this.taxInclusiveTotal = BigDecimal("119.0000")
                        this.amountDue = BigDecimal("119.0000")
                        this.openAmount = BigDecimal("119.0000")
                    }.id
            val contract =
                db.fx.contracts
                    .insert {
                        this.shopId = shopId
                        this.name = "Miete Ladenlokal"
                        this.interval = "MONTHLY"
                        this.dueDay = 1
                        this.startDate = LocalDateTime(2026, 1, 1, 0, 0)
                        this.expectedAmount = BigDecimal("80.0000")
                    }.id
            val instalment =
                db.fx.instalments
                    .insert {
                        this.contractId = contract
                        this.dueDate = LocalDateTime(2026, 8, 1, 0, 0)
                        this.expectedAmount = BigDecimal("80.0000")
                    }.id
            Ids(bankTransaction, invoice, salesInvoice, instalment, manager)
        }
}
