package org.example.project.features.dsfinvk.data.service

import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord

/**
 * One Kassenbuch entry as the DSFinV-K Kassenbuch producers read it: the [header], its [lines] in line-id order, the
 * [cashBook] it was booked in and the entry it corrects ([corrected], null for an ordinary entry).
 */
data class DsfinvkKassenbuchEntry(
    val header: KassenbuchHeaderRecord,
    val lines: List<KassenbuchLineItemRecord>,
    val cashBook: CashBookRecord,
    val corrected: KassenbuchHeaderRecord?,
) {
    companion object {
        /**
         * The period's Kassenbuch entries, in the period's order. The period loads the lines, the book and the corrected
         * original of every entry it holds, so a missing book or original is a row written after the period was read:
         * refuse with the rows named rather than export the entry without it.
         */
        fun of(period: DsfinvkPeriod): List<DsfinvkKassenbuchEntry> =
            period.kassenbuchEntries.map { header ->
                DsfinvkKassenbuchEntry(
                    header = header,
                    lines = period.kassenbuchLines[header.id].orEmpty(),
                    cashBook =
                        period.cashBooks[header.cashBookId]
                            ?: error("DSFinV-K export: cash book ${header.cashBookId} of Kassenbuch entry ${header.id} not loaded with the period"),
                    corrected =
                        header.correctsHeaderId?.let { id ->
                            period.kassenbuchHeadersById[id]
                                ?: error("DSFinV-K export: original $id of Kassenbuch entry ${header.id} not loaded with the period")
                        },
                )
            }
    }
}
