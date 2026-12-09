package org.example.project.features.kassenbuch

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number

/**
 * Test-only: the Beleg-Nr rule the server used before the numeric series (`KassenbuchRepositoryImpl.nextBelegNrBlocking`
 * on `7e6db2fdd`), its body verbatim minus the query. The query was the text `MAX(beleg_nr)` of the month's series in
 * the book, which [legacyNext] takes as the text maximum of [seriesOfMonth]. Never called by main code: it exists so
 * the characterisation cases can state what base issued.
 */
object LegacyBelegNumbers {
    @Suppress("DefaultLocale")
    fun legacyNext(
        seriesOfMonth: List<String>,
        now: LocalDateTime,
    ): String {
        val prefix = String.format("%04d-%02d", now.year, now.month.number)
        val maxBelegNr = seriesOfMonth.maxOrNull()
        val nextSeq = maxBelegNr?.substringAfterLast('-')?.toIntOrNull()?.plus(1) ?: 1
        return String.format("%s-%04d", prefix, nextSeq)
    }
}
