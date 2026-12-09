package org.example.project.testutils.seed.accounting

import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.contract.domain.models.ContractInstalmentRecord
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal

// Statement rows by column and record reads for the accounting tests (step 5 S4i). The writes are row writes (decision
// D4: a statement with an IBAN and no account, or resolved by hand, as an upload or an operator leaves it), each its
// own transaction returning the new id; never call them inside another transactor block. The fixture objects of the
// allocation tests are [AllocationRows].

/** The IBAN of the one own account these fixtures resolve statements to. */
const val OWN_ACCOUNT_IBAN: String = "DE89370400440532013000"

/** A statement with an IBAN and no account (as an upload leaves it before resolution); its id. */
fun TestSeed.statementRow(
    accountIban: String? = OWN_ACCOUNT_IBAN,
    bankAccountId: Long? = null,
    vararg extra: Pair<String, Any?>,
): Long {
    val stamp = if (extra.none { it.first == "created_at" }) listOf("created_at" to currentTimeStamp()) else emptyList()
    return rows.insert(
        "bank_statement",
        "account_iban" to accountIban,
        "bank_account_id" to bankAccountId,
        *stamp.toTypedArray(),
        *extra,
    )
}

/**
 * A transaction of statement [statementId]: [amount], DEBIT, booked and valued now unless [extra] names those columns;
 * its id.
 */
fun TestSeed.transactionRow(
    statementId: Long,
    amount: BigDecimal,
    vararg extra: Pair<String, Any?>,
): Long {
    val named = extra.map { it.first }.toSet()
    val defaults =
        listOf(
            "booking_date" to currentTimeStamp(),
            "value_date" to currentTimeStamp(),
            "credit_debit" to "DEBIT",
        ).filter { it.first !in named }
    return rows.insert(
        "bank_statement_transaction",
        "statement_id" to statementId,
        "amount" to amount,
        *defaults.toTypedArray(),
        *extra,
    )
}

/** Allocation [id] as the repository reads it, or null. */
fun TestSeed.allocation(id: Long): PaymentAllocationRecord? = read { repository<AllocationRepository>().findById(id) }

/** Transaction [id] as the repository reads it. */
fun TestSeed.bankTransaction(id: Long): BankStatementTransactionRecord =
    checkNotNull(read { repository<BankStatementRecordRepository>().transactionsByIds(listOf(id))[id] }) { "no transaction $id" }

/** Sales invoice [id] as the repository reads it. */
fun TestSeed.salesInvoice(id: Long): SalesInvoiceRecord =
    checkNotNull(read { repository<SalesInvoiceRecordRepository>().findById(id) }) { "no sales invoice $id" }

/** Contract instalment [id] as the repository reads it. */
fun TestSeed.instalment(id: Long): ContractInstalmentRecord = checkNotNull(read { repository<ContractRepository>().findInstalment(id) }) { "no instalment $id" }
