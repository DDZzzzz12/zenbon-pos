package org.example.project.features.document.domain.models

/**
 * A `bank_statement` row to insert. [sourceDocumentId] is null for a statement entered without a stored
 * file; a non-null id must name an existing document (the foreign key refuses anything else).
 */
data class NewBankStatement(
    val sourceDocumentId: Long?,
    val header: BankStatementHeader,
)
