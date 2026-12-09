package org.example.project.features.document.domain.models

/**
 * A statement entry joined to its statement's own-account assignment, for matching and the reversal sweep.
 * [bankAccountId] is null while the statement is unassigned.
 */
data class BankTransactionOnAccount(
    val transaction: BankStatementTransactionRecord,
    val bankAccountId: Long?,
)
