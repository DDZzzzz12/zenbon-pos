package org.example.project.features.document.domain.mapper

/**
 * Which optional parts `DocumentViewLoader.load` reads for a page. Links, both legacy metadata rows, the
 * uploader's employee number and the Kassenbuch link are always read; these four flags cover the rest.
 * Call sites use the named constants, so a page's cost is a stated choice.
 *
 * @property linkSummaries the filenames of each link's other end (the detail DTO's linked summaries).
 * @property normalizedAggregates the normalized invoice and bank statement of each document.
 * @property allocationCounts the number of bank transactions allocated to each document.
 * @property statementEntries the entries of each normalized bank statement (the detail panel renders them,
 *   the list only the header); meaningful only with [normalizedAggregates].
 */
data class DocumentViewParts(
    val linkSummaries: Boolean,
    val normalizedAggregates: Boolean,
    val allocationCounts: Boolean,
    val statementEntries: Boolean,
) {
    companion object {
        /** `getDocumentById`: everything, with allocations. */
        val DETAIL = DocumentViewParts(linkSummaries = true, normalizedAggregates = true, allocationCounts = true, statementEntries = true)

        /**
         * Everything, allocations 0: the upload, `updateMetadata`, `updateDocumentStatus` and
         * `updateBankStatementMetadata` responses, `getUnlinkedDocuments` and `getDocumentMetadata`.
         */
        val WRITE_RESPONSE =
            DocumentViewParts(linkSummaries = true, normalizedAggregates = true, allocationCounts = false, statementEntries = true)

        /**
         * `searchDocuments`: no filenames (the list item carries ids only), with allocations, and statement
         * headers without their entries (the list renders the header only).
         */
        val LIST = DocumentViewParts(linkSummaries = false, normalizedAggregates = true, allocationCounts = true, statementEntries = false)

        /**
         * The Eigenbeleg and Z-Bon responses: never an invoice nor a bank statement, so no normalized
         * aggregates, and no allocations.
         */
        val GENERATED =
            DocumentViewParts(linkSummaries = true, normalizedAggregates = false, allocationCounts = false, statementEntries = false)
    }
}
