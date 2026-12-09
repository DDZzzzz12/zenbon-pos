package org.example.project.testutils.seed.accounting

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.uuid
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

/**
 * The rows an allocation test needs on either side of it (step 5 S4i): the TestDb twin of the H2 fixture objects
 * `features.allocation.AllocationFixtures` and `ContractFixtures.newInstalment`, which tests outside this slice still
 * use, method for method. Like them it runs inside the caller's transaction when one is open (`AccountingScopeTest.tx`)
 * and in one of its own otherwise; rows are written straight into their tables ([AccountingTables], decision D4: shapes
 * no repository writes — an invoice with no document, an ISSUED sales invoice with no signing, a statement resolved by
 * hand, a cash-book entry with no TSE run, a historic allocation) and read back as snapshots or records.
 */
class AllocationRows(
    private val seed: TestSeed,
) {
    private val engine: DatabaseEngine by lazy { seed.repository() }
    private val rows by lazy { AmbientRows(engine) }

    /** The table access these fixtures write through. */
    val tables by lazy { AccountingTables(engine) }

    fun newInvoice(
        gross: BigDecimal,
        number: String = "RE-2026-0001",
    ): DbInvoice =
        tables.invoices.insert {
            invoiceNumber = number
            taxInclusiveTotal = gross
            createdAt = currentTimeStamp()
        }

    /** An invoice whose `amountDue` differs from its gross — the residual reads `amountDue` first. */
    fun newInvoiceWithAmountDue(
        gross: BigDecimal,
        due: BigDecimal,
        number: String = "RE-2026-0002",
    ): DbInvoice =
        tables.invoices.insert {
            invoiceNumber = number
            taxInclusiveTotal = gross
            amountDue = due
            createdAt = currentTimeStamp()
        }

    /** An issued STANDALONE invoice — the AR target the SALES_INVOICE kind settles. */
    fun newSalesInvoice(
        gross: BigDecimal,
        number: String = "RG-2027-00001",
        origin: RevenueOrigin = RevenueOrigin.STANDALONE,
    ): DbSalesInvoice {
        val shop = firstShopId()
        return tables.salesInvoices.insert {
            this.shopId = shop
            revenueOrigin = origin
            status = SalesInvoiceStatus.ISSUED
            invoiceNumber = number
            buyerName = "Musterfirma GmbH"
            issueDate = currentTimeStamp()
            serviceDate = currentTimeStamp()
            taxInclusiveTotal = gross
            amountDue = gross
            openAmount = gross
        }
    }

    fun newBankTransaction(value: BigDecimal): DbBankTransaction {
        val statement =
            tables.statements.insert {
                accountIban = OWN_ACCOUNT_IBAN
                createdAt = currentTimeStamp()
            }
        return tables.transactions.insert {
            this.statementId = statement.id
            bookingDate = currentTimeStamp()
            valueDate = currentTimeStamp()
            amount = value
            creditDebit = "DEBIT"
        }
    }

    /**
     * A transaction on a statement that **has** been resolved to one of our accounts. The account is looked up before
     * it is created: `bank_account.iban` is unique.
     */
    fun newResolvedBankTransaction(
        value: BigDecimal,
        counterparty: String? = "Metro AG",
        iban: String? = "DE02120300000000202051",
        remittance: String? = "RE-2026-0001",
    ): DbBankTransaction {
        val account =
            tables.bankAccounts.find("iban" to OWN_ACCOUNT_IBAN).firstOrNull()
                ?: tables.bankAccounts.insert {
                    this.shopId = firstShopId()
                    this.iban = OWN_ACCOUNT_IBAN
                    bankName = "Sparkasse"
                    createdAt = currentTimeStamp()
                }
        val statement =
            tables.statements.insert {
                accountIban = OWN_ACCOUNT_IBAN
                this.bankAccountId = account.id
                createdAt = currentTimeStamp()
            }
        return tables.transactions.insert {
            this.statementId = statement.id
            bookingDate = currentTimeStamp()
            valueDate = currentTimeStamp()
            amount = value
            creditDebit = "DEBIT"
            counterpartyName = counterparty
            counterpartyIban = iban
            remittanceUnstructured = remittance
        }
    }

    /**
     * A CASH_EXPENSE header of the first shop's fiscal book; its id. Booked by `admin` when it exists, else by the first
     * employee (the old fixture took `Employee.all().first()`).
     */
    fun newKassenbuchHeader(
        total: BigDecimal,
        belegNr: String = "2026-08-0001",
    ): Long =
        rows.ambient {
            val shop = firstShopId()
            rows.insert(
                "kassenbuch_header",
                listOf(
                    "shop_id" to shop,
                    "cash_book_id" to seed.repository<CashBookRecordRepository>().fiscalBookFor(shop).id,
                    "employee_id" to employeeId(),
                    "entry_type" to KassenbuchEntryType.CASH_EXPENSE,
                    "beleg_nr" to belegNr,
                    "beleg_datum" to "13.08.2026",
                    "belegtext" to "Lieferantenrechnung bar bezahlt",
                    "waehrung" to "EUR",
                    "total_amount" to total,
                    "current_balance" to total,
                    "created_at" to currentTimeStamp(),
                ),
            )
        }

    /**
     * One shop-owned contract carrying a single instalment; [expected] lands on the instalment, which is what the
     * residual is computed against.
     */
    fun newInstalment(
        expected: BigDecimal?,
        dueDate: LocalDateTime = LocalDateTime(2026, 6, 1, 0, 0),
        name: String = "Miete Ladenlokal",
    ): DbInstalment {
        val shop = firstShopId()
        val contract =
            tables.contracts.insert {
                this.shopId = shop
                this.name = name
                interval = ContractInterval.MONTHLY.name
                dueDay = dueDate.day
                startDate = LocalDateTime(2026, 1, 1, 0, 0)
                expectedAmount = expected
            }
        return tables.instalments.insert {
            this.contractId = contract.id
            this.dueDate = dueDate
            this.expectedAmount = expected
        }
    }

    // --- payment_allocation rows (table inserts; read back as records) ---

    @Suppress("LongParameterList")
    fun insert(
        sourceKind: String,
        targetKind: String,
        amount: BigDecimal,
        matchedBy: String,
        bankTransactionId: Long? = null,
        kassenbuchHeaderId: Long? = null,
        billId: Long? = null,
        invoiceId: Long? = null,
        salesInvoiceId: Long? = null,
        contractInstalmentId: Long? = null,
        counterKassenbuchHeaderId: Long? = null,
        counterBankAccountId: Long? = null,
        accountNo: String? = null,
        bookingText: String? = null,
        matchedSignal: String? = null,
        confidence: BigDecimal? = null,
        note: String? = null,
        createdAt: LocalDateTime? = null,
        createdBy: String? = null,
    ): Long =
        rows.insert(
            "payment_allocation",
            listOf(
                "source_kind" to sourceKind,
                "target_kind" to targetKind,
                "amount" to amount,
                "matched_by" to matchedBy,
                "bank_transaction_id" to bankTransactionId,
                "kassenbuch_header_id" to kassenbuchHeaderId,
                "bill_id" to billId,
                "invoice_id" to invoiceId,
                "sales_invoice_id" to salesInvoiceId,
                "contract_instalment_id" to contractInstalmentId,
                "counter_kassenbuch_header_id" to counterKassenbuchHeaderId,
                "counter_bank_account_id" to counterBankAccountId,
                "account_no" to accountNo,
                "booking_text" to bookingText,
                "matched_signal" to matchedSignal,
                "confidence" to confidence,
                "note" to note,
                "created_by" to createdBy,
                "created_at" to (createdAt ?: currentTimeStamp()),
            ),
        )

    fun find(id: Long): PaymentAllocationRecord? = rows.ambient { seed.repository<AllocationRepository>().findById(id) }

    fun count(): Long = rows.select("payment_allocation").size.toLong()

    fun forSalesInvoice(salesInvoiceId: Long): List<PaymentAllocationRecord> =
        rows.ambient {
            rows
                .select("payment_allocation", listOf("sales_invoice_id" to salesInvoiceId))
                .map { requireNotNull(find((it.getValue("id") as Number).toLong())) }
        }

    fun setMatchedSignal(
        id: Long,
        signal: String?,
    ) {
        rows.update("payment_allocation", id, listOf("matched_signal" to signal))
    }

    private fun firstShopId(): Long = (rows.select("shop_info", orderBy = "shop_id").first().getValue("shop_id") as Number).toLong()

    private fun employeeId(): UUID {
        val employees = rows.select("employees", orderBy = "employee_id")
        val chosen = employees.firstOrNull { it["username"] == "admin" } ?: employees.first()
        return chosen.uuid("employee_id")
    }
}
