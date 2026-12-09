package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * The writable fields of a `document_bank_statement_metadata` row. A null [currency] keeps the stored one
 * (or the `EUR` default on insert); every other field is written as given, null included. Balances are
 * rounded HALF_UP to scale 2 on write.
 */
data class BankStatementMetadataValues(
    val bankName: String? = null,
    val bic: String? = null,
    val iban: String? = null,
    val accountNumber: String? = null,
    val statementNumber: String? = null,
    val statementDate: LocalDateTime? = null,
    val periodStart: LocalDateTime? = null,
    val periodEnd: LocalDateTime? = null,
    val openingBalance: BigDecimal? = null,
    val closingBalance: BigDecimal? = null,
    val currency: String? = null,
    val transactionsJson: String? = null,
)
