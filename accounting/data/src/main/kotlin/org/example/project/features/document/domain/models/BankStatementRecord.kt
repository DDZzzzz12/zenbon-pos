package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `bank_statement` row, every column, as `BankStatementRecordRepository` reads it.
 *
 * [sourceDocumentId] is null for a statement entered without a file. [bankAccountId] is null until the
 * account resolver or a person has assigned one of our own accounts, which is the normal state after an
 * upload. [overlappingStatementId] is the earliest stored statement of the same account whose period overlaps
 * this one, set at ingest. The balances are at scale 4. [updatedAt] is stamped by an entry replacement only.
 */
data class BankStatementRecord(
    val id: Long,
    val sourceDocumentId: Long?,
    val bankAccountId: Long?,
    val format: String,
    val accountIban: String?,
    val accountBic: String?,
    val bankName: String?,
    val accountNumber: String?,
    val statementNumber: String?,
    val legalSequenceNumber: String?,
    val statementDate: LocalDateTime?,
    val periodStart: LocalDateTime?,
    val periodEnd: LocalDateTime?,
    val openingBalance: BigDecimal?,
    val closingBalance: BigDecimal?,
    val currency: String,
    val overlappingStatementId: Long?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
)
