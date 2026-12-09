package org.example.project.features.document.domain.mapper

import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.BankStatementTransactionRecord

/**
 * One normalized bank statement with its entries, as the document views map it.
 *
 * [transactions] is in id order, and **null when not loaded**: the document list renders the header only,
 * so `DocumentViewLoader` reads the entries only when `DocumentViewParts.statementEntries` asks for them. The
 * mappers that render entries refuse a null list rather than render a statement without its entries.
 */
data class BankStatementAggregate(
    val statement: BankStatementRecord,
    val transactions: List<BankStatementTransactionRecord>?,
)
