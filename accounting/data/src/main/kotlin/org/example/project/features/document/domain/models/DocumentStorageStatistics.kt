package org.example.project.features.document.domain.models

/**
 * Counts over the **active** documents. [customCount] is every active document whose type is none of
 * `INVOICE`, `BANK_STATEMENT`, `CONTRACTS`, `EIGENBELEG` and `ZBON_REPORT` (so `OUTGOING_INVOICE` counts as
 * custom); [totalStorageBytes] sums their `file_size`.
 */
data class DocumentStorageStatistics(
    val totalDocuments: Long,
    val invoiceCount: Long,
    val bankStatementCount: Long,
    val contractsCount: Long,
    val customCount: Long,
    val totalStorageBytes: Long,
)
