/**
 * Kassenbuch-side implementation of the document feature's link lookup.
 *
 * @since 2.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.kassenbuch.data.service

import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.document.domain.service.DocumentKassenbuchLinkResolver
import org.example.project.features.kassenbuch.domain.models.KassenbuchLinkSummaryRecord
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.utils.formatter.toDecimalString

/**
 * Resolves the Kassenbuch entry that references a document, from [kassenbuch]'s records.
 *
 * The document mapper used to run this query itself; owning it here keeps the Kassenbuch schema
 * behind the Kassenbuch feature. `linked_document_id` is unique, so there is at most one match.
 *
 * Runs inside the caller's transaction (`Transactor.run`) and opens none. [kassenbuch] reads one chunk of ids
 * per query, so a document page costs one Kassenbuch query, not one per row. The single lookup is the batched
 * one over one id, so the two cannot build the summary differently.
 */
class KassenbuchDocumentLinkResolver(
    private val kassenbuch: KassenbuchRecordRepository,
) : DocumentKassenbuchLinkResolver {
    override fun findLinkedKassenbuch(documentId: Long): DocumentDto.LinkedKassenbuchSummary? = findLinkedKassenbuchFor(listOf(documentId))[documentId]

    override fun findLinkedKassenbuchFor(documentIds: Collection<Long>): Map<Long, DocumentDto.LinkedKassenbuchSummary> =
        kassenbuch.linkSummaries(documentIds).mapValues { (_, summary) -> summary.toLinkSummary() }

    override fun linkedAmong(documentIds: Collection<Long>): Set<Long> = kassenbuch.linkedAmong(documentIds)

    private fun KassenbuchLinkSummaryRecord.toLinkSummary(): DocumentDto.LinkedKassenbuchSummary =
        DocumentDto.LinkedKassenbuchSummary(
            headerId = headerId,
            belegNr = belegNr,
            belegtext = belegtext,
            belegDatum = belegDatum,
            totalAmount = totalAmount.toDecimalString(),
        )
}
