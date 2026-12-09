package org.example.project.features.document.data.service

import org.example.project.features.document.data.repository.InvoiceStornoRule
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceStornoKey
import org.example.project.features.document.domain.repository.InvoiceRecordRepository

/**
 * [InvoiceStornoRule] over [InvoiceRecord]s: each call loads the candidates of the records' Belege with one
 * [InvoiceRecordRepository.stornoKeysOnDocuments] (chunked) and applies the rule. Runs inside the caller's
 * transaction; opens none.
 */
class InvoiceStornoResolver(
    private val invoices: InvoiceRecordRepository,
) {
    /** The Storno pair of every record that is half of one, keyed by that record's id; live records are absent. */
    fun pairsFor(records: Collection<InvoiceRecord>): Map<Long, InvoiceStornoPairIds> {
        val candidates = candidatesFor(records)
        return records
            .mapNotNull { record ->
                InvoiceStornoRule
                    .pairOf(keyOf(record), candidates)
                    ?.let { (original, correction) -> record.id to InvoiceStornoPairIds(original.id, correction.id) }
            }.toMap()
    }

    fun isFrozen(record: InvoiceRecord): Boolean = InvoiceStornoRule.isFrozen(keyOf(record), candidatesFor(listOf(record)))

    /** The ids among [records] that are either half of a Storno. */
    fun frozenIdsAmong(records: Collection<InvoiceRecord>): Set<Long> = InvoiceStornoRule.frozenIdsAmong(records.map(::keyOf), candidatesFor(records))

    /** The ids among [records] that are cancelled originals (not the corrections). */
    fun cancelledIdsAmong(records: Collection<InvoiceRecord>): Set<Long> = InvoiceStornoRule.cancelledIdsAmong(records.map(::keyOf), candidatesFor(records))

    /**
     * Every invoice on [records]' Belege as Storno keys (one chunked read): the candidates [InvoiceStornoRule]
     * takes, for a caller that applies the rule itself (the cancellation's refusals).
     */
    fun candidatesFor(records: Collection<InvoiceRecord>): List<InvoiceStornoKey> {
        val documentIds = records.mapNotNull { it.sourceDocumentId }.distinct()
        if (documentIds.isEmpty()) return emptyList()
        return invoices.stornoKeysOnDocuments(documentIds)
    }

    /** The record's Storno key, the shape [InvoiceStornoRule] works on. */
    fun keyOf(record: InvoiceRecord) =
        InvoiceStornoKey(
            id = record.id,
            sourceDocumentId = record.sourceDocumentId,
            extractionSource = record.header.extractionSource,
            invoiceNumber = record.header.invoiceNumber,
            precedingInvoiceReference = record.header.precedingInvoiceReference,
        )
}
