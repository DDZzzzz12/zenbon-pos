package org.example.project.features.kassenbuch.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number

/**
 * The Beleg-Nr series of a cash book: `yyyy-MM-NNNN`, one continuous series per book and calendar month. Pure: the
 * caller reads the month's series (every `beleg_nr` of the book starting with [prefix] and a `-`) and passes the clock.
 *
 * [next] is one more than the **numeric** maximum of the series' tails (the part after the last `-`). Only a tail that
 * is non-empty and all ASCII digits counts; any other tail is ignored, so it neither resets nor ends the series. The
 * number is formatted `%04d`: four digits below 10 000 (`…-0001` … `…-9999`), the plain number from there
 * (`…-10000`, `…-10001`, …). `beleg_nr` is `varchar(20)` and the prefix with its `-` takes 8 characters, so a tail of
 * up to 12 digits fits; a tail too long for a [Long] is ignored like a non-numeric one.
 *
 * A text maximum would put `…-9999` above `…-10000` and issue `…-10000` again on every booking past it; that is why
 * no query orders or `MAX`es `beleg_nr`.
 */
object KassenbuchBelegNumbers {
    /** The month part of every number issued at [now]: `yyyy-MM`. */
    @Suppress("DefaultLocale")
    fun prefix(now: LocalDateTime): String = String.format("%04d-%02d", now.year, now.month.number)

    /** The next number of the series [seriesOfMonth] (the book's numbers of [now]'s month, in any order). */
    @Suppress("DefaultLocale")
    fun next(
        seriesOfMonth: List<String>,
        now: LocalDateTime,
    ): String {
        val highest = seriesOfMonth.mapNotNull(::numericTail).maxOrNull() ?: 0L
        return String.format("%s-%04d", prefix(now), highest + 1)
    }

    private fun numericTail(belegNr: String): Long? {
        val tail = belegNr.substringAfterLast('-')
        if (tail.isEmpty() || !tail.all { it in '0'..'9' }) return null
        return tail.toLongOrNull()
    }
}
