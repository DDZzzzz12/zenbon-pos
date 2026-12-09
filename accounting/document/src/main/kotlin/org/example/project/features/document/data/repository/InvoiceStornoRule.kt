package org.example.project.features.document.data.repository

import org.example.project.features.document.domain.models.InvoiceStornoKey

/**
 * How a cancelled incoming invoice and its correction (Storno, T9-19) find each other — the one definition,
 * pure, on [InvoiceStornoKey]s. Why the pair is expressed this way is on [InvoiceStorno].
 *
 * A **correction** is a key whose `extraction_source` is [InvoiceStorno.EXTRACTION_SOURCE]. It cancels an
 * original when both sit on the **same, non-null** Beleg, its preceding reference equals the original's
 * invoice number (Kotlin `==`, so a null number pairs with a null reference) and its id is higher. When
 * several keys qualify, the **lowest id** wins on either side.
 *
 * `candidates` is always "every invoice on the same documents" (a superset is fine: keys on other documents
 * are ignored), which is what the record loader (`InvoiceRecordRepository.stornoKeysOnDocuments`) feeds it.
 */
object InvoiceStornoRule {
    fun isCorrection(key: InvoiceStornoKey): Boolean = key.extractionSource == InvoiceStorno.EXTRACTION_SOURCE

    /** The correction that cancels [original], or null while it is live, has no Beleg, or is a correction itself. */
    fun correctionOf(
        original: InvoiceStornoKey,
        candidates: Collection<InvoiceStornoKey>,
    ): InvoiceStornoKey? {
        if (isCorrection(original)) return null
        val documentId = original.sourceDocumentId ?: return null
        return candidates
            .filter { candidate ->
                candidate.sourceDocumentId == documentId &&
                    isCorrection(candidate) &&
                    candidate.precedingInvoiceReference == original.invoiceNumber &&
                    candidate.id > original.id
            }.minByOrNull { it.id }
    }

    /** The original [correction] cancels, or null when [correction] is not one or pairs with nothing. */
    fun originalOf(
        correction: InvoiceStornoKey,
        candidates: Collection<InvoiceStornoKey>,
    ): InvoiceStornoKey? {
        if (!isCorrection(correction)) return null
        val documentId = correction.sourceDocumentId ?: return null
        return candidates
            .filter { candidate ->
                candidate.sourceDocumentId == documentId &&
                    !isCorrection(candidate) &&
                    candidate.invoiceNumber == correction.precedingInvoiceReference &&
                    candidate.id < correction.id
            }.minByOrNull { it.id }
    }

    /** The (original, correction) pair [key] belongs to, from either side; null for a live invoice. */
    fun pairOf(
        key: InvoiceStornoKey,
        candidates: Collection<InvoiceStornoKey>,
    ): Pair<InvoiceStornoKey, InvoiceStornoKey>? =
        if (isCorrection(key)) {
            originalOf(key, candidates)?.let { it to key }
        } else {
            correctionOf(key, candidates)?.let { key to it }
        }

    /** Either half of a Storno (a correction is frozen on its own): no content or booking write, never an open item. */
    fun isFrozen(
        key: InvoiceStornoKey,
        candidates: Collection<InvoiceStornoKey>,
    ): Boolean = isCorrection(key) || correctionOf(key, candidates) != null

    /** The ids among [keys] that are either half of a Storno. */
    fun frozenIdsAmong(
        keys: Collection<InvoiceStornoKey>,
        candidates: Collection<InvoiceStornoKey>,
    ): Set<Long> = keys.filter { isFrozen(it, candidates) }.map { it.id }.toSet()

    /** The ids among [keys] whose correction exists: the cancelled originals only, not the corrections. */
    fun cancelledIdsAmong(
        keys: Collection<InvoiceStornoKey>,
        candidates: Collection<InvoiceStornoKey>,
    ): Set<Long> = keys.filter { correctionOf(it, candidates) != null }.map { it.id }.toSet()

    /**
     * The non-corrections on [original]'s Beleg with its invoice number (null-safe), [original] itself included
     * when it is among [candidates]; more than one makes a cancellation ambiguous. Zero without a Beleg.
     */
    fun liveTwinCount(
        original: InvoiceStornoKey,
        candidates: Collection<InvoiceStornoKey>,
    ): Int {
        val documentId = original.sourceDocumentId ?: return 0
        return candidates.count { candidate ->
            candidate.sourceDocumentId == documentId &&
                !isCorrection(candidate) &&
                candidate.invoiceNumber == original.invoiceNumber
        }
    }
}
