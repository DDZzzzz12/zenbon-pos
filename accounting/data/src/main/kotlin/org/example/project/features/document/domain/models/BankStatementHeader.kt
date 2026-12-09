package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * The 13 parsed header columns of one `bank_statement` row: what `BankStatementRecordRepository` writes on
 * create and replaces in full on `updateHeader`, so the two writes cannot drift apart.
 *
 * **No defaults, on purpose.** Both writes are full writes, nulls included: a default would let an omitted
 * argument null a column silently. Identity (`source_document_id`), the account assignment, the overlap
 * pointer and the stamps are not here.
 *
 * [format] is `camt053` | `mt940` | `pdf` | `manual`. The balances are DECIMAL(19,4): written rounded HALF_UP
 * to scale 4 and read back at it.
 */
data class BankStatementHeader(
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
)
