package org.example.project.features.kassenbuch.domain

import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.utils.formatter.formatVorzBetragForDatev

/**
 * The DATEV texts of a Kassenbuch entry, on records: the booking text, the DDMM date, the per-line export lines and
 * the export readiness. Pure; the bodies are the `KassenbuchHeader`/`KassenbuchLineItem` entity methods, moved
 * verbatim, so the strings are byte-identical to what the entities produced.
 *
 * Two different date fields are deliberate and kept as the entities had them: an entry's [datevExportLines] carry
 * the DDMM [datevDateString], a single line's [datevExportLine] carries the stored `DD.MM.YYYY` Beleg date.
 */
object KassenbuchDatevText {
    /** The Beleg text, then `RechNr: <belegNr>`, joined by ` | ` and cut to DATEV's 500 characters. */
    fun formattedBookingText(header: KassenbuchHeaderRecord): String {
        val parts = mutableListOf<String>()

        if (header.belegtext.isNotBlank()) {
            parts.add(header.belegtext)
        }

        parts.add("RechNr: ${header.belegNr}")

        return parts.joinToString(" | ").take(500) // DATEV limit
    }

    /** DDMM from the stored `DD.MM.YYYY` Beleg date. */
    fun datevDateString(header: KassenbuchHeaderRecord): String = header.belegDatum.replace(".", "").take(4)

    /** Whether the entry can be exported: a non-blank Beleg text and at least one line. */
    fun canBeExported(view: KassenbuchEntryView): Boolean = view.header.belegtext.isNotBlank() && view.lines.count() > 0

    /** One `;`-joined DATEV export line per line of the entry, in line order. */
    fun datevExportLines(view: KassenbuchEntryView): List<String> {
        val header = view.header
        return view.lines.map { lineItem ->
            // Combine belegtext: use line item's if available, otherwise header's
            // Format: "Header text - Line text" or just "Header text"
            // Max length: 60 characters (DATEV limit)
            val combinedBelegtext = formatBelegtext(header.belegtext, lineItem.belegtext)

            val fields =
                listOf(
                    header.waehrung,
                    formatVorzBetragForDatev(lineItem.vorzBetrag),
                    header.belegNr,
                    datevDateString(header),
                    combinedBelegtext,
                    lineItem.ustSatz ?: "",
                    header.bu ?: "",
                    header.gegenkonto ?: "",
                    header.kost1 ?: "",
                    header.kost2 ?: "",
                    lineItem.kostmenge?.toString() ?: "",
                    lineItem.skonto?.toString() ?: "",
                    header.nachricht ?: "",
                )
            fields.joinToString(";")
        }
    }

    /** The line's text: the header's, or `Header - Line` when the line has its own, cut to 60 characters. */
    fun effectiveBelegtext(
        header: KassenbuchHeaderRecord,
        line: KassenbuchLineItemRecord,
    ): String =
        if (line.belegtext.isNullOrBlank()) {
            // Use header text only
            header.belegtext.take(60)
        } else {
            // Combine: "Header - Line" format
            "${header.belegtext} - ${line.belegtext}".take(60)
        }

    /** The `;`-joined DATEV export line of one line; its date is the stored `DD.MM.YYYY` Beleg date. */
    fun datevExportLine(
        header: KassenbuchHeaderRecord,
        line: KassenbuchLineItemRecord,
    ): String {
        val h = header
        val fields =
            listOf(
                h.waehrung,
                formatVorzBetragForDatev(line.vorzBetrag),
                h.belegNr,
                h.belegDatum,
                effectiveBelegtext(header, line),
                line.ustSatz ?: "",
                h.bu ?: "",
                h.gegenkonto ?: "",
                h.kost1 ?: "",
                h.kost2 ?: "",
                line.kostmenge?.toString() ?: "",
                line.skonto?.toString() ?: "",
                h.nachricht ?: "",
            )
        return fields.joinToString(";")
    }

    /**
     * The header text, or `Header - Line` when [lineText] is not blank, cut to DATEV's 60 characters.
     */
    private fun formatBelegtext(
        headerText: String,
        lineText: String?,
    ): String =
        if (lineText.isNullOrBlank()) {
            // Use header text only, truncate to 60 chars
            headerText.take(60)
        } else {
            // Combine: "Header - Line" format
            val combined = "$headerText - $lineText"
            combined.take(60)
        }
}
