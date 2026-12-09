package org.example.project.features.document.domain.mapper

import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.document.domain.models.DocumentLinkRecord
import org.example.project.features.document.domain.models.LegacyBankStatementMetadataRecord
import org.example.project.features.document.domain.models.LegacyInvoiceMetadataRecord

/**
 * Everything the document mapper needs about one document beyond its own row, loaded for a whole page by
 * `DocumentViewLoader`. It has **no defaults**: a call site cannot silently drop the normalized leg (the
 * whole-record `invoice ?: legacy` rule needs both sides).
 *
 * @property links the links touching the document, as-document first, then as-statement; a self-link is
 *   in both, so it counts twice.
 * @property linkedFilenames filename by document id for every link end; empty unless the loader read
 *   `DocumentViewParts.linkSummaries`.
 * @property invoice the normalized invoice (the earliest by id) with its children, booking and Storno, null
 *   when there is none or the loader did not read `DocumentViewParts.normalizedAggregates`.
 * @property bankStatement the normalized bank statement (the earliest by id), under the same rule as
 *   [invoice]; its entries are loaded only when the loader read `DocumentViewParts.statementEntries`.
 * @property allocationCount 0 unless the loader read `DocumentViewParts.allocationCounts`.
 */
data class DocumentView(
    val links: List<DocumentLinkRecord>,
    val linkedFilenames: Map<Long, String>,
    val legacyInvoice: LegacyInvoiceMetadataRecord?,
    val legacyStatement: LegacyBankStatementMetadataRecord?,
    val uploaderNumber: String,
    val kassenbuch: DocumentDto.LinkedKassenbuchSummary?,
    val invoice: InvoiceAggregate?,
    val bankStatement: BankStatementAggregate?,
    val allocationCount: Int,
)
