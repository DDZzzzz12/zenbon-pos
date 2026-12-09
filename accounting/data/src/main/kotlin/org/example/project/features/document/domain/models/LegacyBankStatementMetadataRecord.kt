package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `document_bank_statement_metadata` row, all 14 columns; [documentId] is `pdf_document_id`. Balances are
 * at the column scale (2).
 */
data class LegacyBankStatementMetadataRecord(
    val id: Long,
    val documentId: Long,
    val bankName: String?,
    val bic: String?,
    val iban: String?,
    val accountNumber: String?,
    val statementNumber: String?,
    val statementDate: LocalDateTime?,
    val periodStart: LocalDateTime?,
    val periodEnd: LocalDateTime?,
    val openingBalance: BigDecimal?,
    val closingBalance: BigDecimal?,
    val currency: String,
    val transactionsJson: String?,
)
