package org.example.project.features.document.domain.repository

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One statement entry to write — one field per `BankStatementTransactionTable` column.
 *
 * Grouped so the call site cannot silently drop one: the model this replaces kept entries in a
 * JSON blob whose DTO carried four fields, and everything else the extractor produced was lost
 * at that boundary.
 *
 * [amount] is always positive; direction is in [creditDebit] (`CREDIT` | `DEBIT`), matching
 * ISO 20022's `CdtDbtInd`. [rawEntry] is an additive escape hatch for unmodelled CAMT fields —
 * no business logic reads it, but it belongs here so nothing is discarded on the way in.
 */
data class BankTransactionRow(
    val bookingDate: LocalDateTime,
    val valueDate: LocalDateTime,
    val amount: BigDecimal,
    val currency: String = "EUR",
    val creditDebit: String,
    val status: String? = null,
    val bankTxDomain: String? = null,
    val bankTxFamily: String? = null,
    val bankTxSubFamily: String? = null,
    val accountServicerReference: String? = null,
    val endToEndId: String? = null,
    val mandateId: String? = null,
    val creditorId: String? = null,
    val counterpartyName: String? = null,
    val counterpartyIban: String? = null,
    val counterpartyBic: String? = null,
    val remittanceUnstructured: String? = null,
    val remittanceStructuredRef: String? = null,
    val reversalIndicator: Boolean = false,
    val rawEntry: String? = null,
)
