package org.example.project.features.kassenbuch.data.service

import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg

/**
 * The Eigenbeleg of one Kassenbuch entry, rendered before the entry's locked transaction and recorded inside it
 * (follow-up 12): the correction's Storno leg, the cash count, the cash tip payout and its storno. A refused entry
 * therefore leaves no `documents` row (its file stays in the storage, unrecorded, as with every other prerendered
 * Eigenbeleg).
 *
 * [forecastBelegNr] is the Beleg-Nr the PDF prints as the entry's own number, read ahead without the lock; null when
 * the content does not carry the entry's number (a Storno prints `STORNO-<original>`). Under the lock the entry derives
 * its number again, before its first insert; when that differs, [ForecastMoved] rolls the transaction back and the
 * caller renders again with the number seen under the lock.
 */
internal class PrerenderedEntryEigenbeleg(
    val rendered: RenderedEigenbeleg,
    val forecastBelegNr: String?,
) {
    /** Thrown inside the entry's locked transaction, before any insert: the entry's number is [lockedBelegNr] now. */
    class ForecastMoved(
        val lockedBelegNr: String,
        forecastBelegNr: String,
    ) : Exception("Eigenbeleg forecast Beleg-Nr $forecastBelegNr, the entry gets $lockedBelegNr")
}
