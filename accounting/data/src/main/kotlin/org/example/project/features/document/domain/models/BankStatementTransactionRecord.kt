package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `bank_statement_transaction` row (a statement entry), every column, as `BankStatementRecordRepository`
 * reads it.
 *
 * [amount] is always positive at scale 4; the direction is [creditDebit] (`CREDIT` | `DEBIT`). [openAmount]
 * is the residual the allocation code maintains: null means "no residual computed yet", which is not zero.
 * [reversalProcessedAt] is set once the reversal sweep has handled a reversal entry.
 * [duplicateOfTransactionId] points at the earlier entry this one repeats; the database clears it when that
 * entry is deleted.
 */
data class BankStatementTransactionRecord(
    val id: Long,
    val statementId: Long,
    val bookingDate: LocalDateTime,
    val valueDate: LocalDateTime,
    val amount: BigDecimal,
    val currency: String,
    val creditDebit: String,
    val status: String?,
    val bankTxDomain: String?,
    val bankTxFamily: String?,
    val bankTxSubFamily: String?,
    val accountServicerReference: String?,
    val endToEndId: String?,
    val mandateId: String?,
    val creditorId: String?,
    val counterpartyName: String?,
    val counterpartyIban: String?,
    val counterpartyBic: String?,
    val remittanceUnstructured: String?,
    val remittanceStructuredRef: String?,
    val reversalIndicator: Boolean,
    val reversalProcessedAt: LocalDateTime?,
    val rawEntry: String?,
    val openAmount: BigDecimal?,
    val duplicateOfTransactionId: Long?,
)
