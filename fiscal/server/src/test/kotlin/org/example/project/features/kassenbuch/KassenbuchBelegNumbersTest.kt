package org.example.project.features.kassenbuch

import kotlinx.datetime.LocalDateTime
import org.example.project.features.kassenbuch.LegacyBelegNumbers.legacyNext
import org.example.project.features.kassenbuch.domain.KassenbuchBelegNumbers
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The Beleg-Nr series rule (fiscal slice 4, ruling 7): one more than the **numeric** maximum of the month's tails.
 * The `base:` cases pin what the server issued before ([LegacyBelegNumbers]); the two that differ from the new rule
 * (past `…-9999`, a non-numeric tail) are the intended change, and the sweep shows that below 10 000 nothing changes.
 */
class KassenbuchBelegNumbersTest {
    private val march = LocalDateTime(2026, 3, 14, 10, 30)

    private fun n(tail: String) = "2026-03-$tail"

    @Test
    fun `empty series starts at 0001`() {
        assertEquals("2026-03-0001", KassenbuchBelegNumbers.next(emptyList(), march))
    }

    @Test
    fun `0009 then 0010`() {
        assertEquals("2026-03-0010", KassenbuchBelegNumbers.next(listOf(n("0007"), n("0009"), n("0008")), march))
    }

    @Test
    fun `the month comes from now`() {
        assertEquals("2026-12", KassenbuchBelegNumbers.prefix(LocalDateTime(2026, 12, 31, 23, 59, 59)))
        assertEquals("2027-01", KassenbuchBelegNumbers.prefix(LocalDateTime(2027, 1, 1, 0, 0)))
        assertEquals("2026-12-0004", KassenbuchBelegNumbers.next(listOf("2026-12-0003"), LocalDateTime(2026, 12, 31, 23, 59)))
        assertEquals("2027-01-0001", KassenbuchBelegNumbers.next(emptyList(), LocalDateTime(2027, 1, 1, 0, 0)))
        assertEquals("0987-04-0001", KassenbuchBelegNumbers.next(emptyList(), LocalDateTime(987, 4, 1, 0, 0)))
    }

    @Test
    fun `a month already holding 9999 and 10000 gets 10001`() {
        assertEquals("2026-03-10001", KassenbuchBelegNumbers.next(listOf(n("9999"), n("10000")), march))
        assertEquals("2026-03-10001", KassenbuchBelegNumbers.next(listOf(n("10000"), n("9999")), march))
    }

    @Test
    fun `9998 then 9999 then 10000 then 10001`() {
        val series = mutableListOf(n("9997"))
        val issued =
            (1..4).map {
                KassenbuchBelegNumbers.next(series, march).also { series += it }
            }
        assertEquals(listOf(n("9998"), n("9999"), n("10000"), n("10001")), issued)
    }

    @Test
    fun `the format below 10000 is four digits, at and past 10000 the plain number`() {
        assertEquals(n("0001"), KassenbuchBelegNumbers.next(listOf(n("0000")), march))
        assertEquals(n("0100"), KassenbuchBelegNumbers.next(listOf(n("0099")), march))
        assertEquals(n("9999"), KassenbuchBelegNumbers.next(listOf(n("9998")), march))
        assertEquals(n("10000"), KassenbuchBelegNumbers.next(listOf(n("9999")), march))
        assertEquals(n("123457"), KassenbuchBelegNumbers.next(listOf(n("123456")), march))
        // The widest tail beleg_nr (varchar(20)) can hold: 12 digits after the 8-character prefix.
        assertEquals(20, KassenbuchBelegNumbers.next(listOf(n("999999999998")), march).length)
    }

    @Test
    fun `a non-numeric tail is ignored, not a reset`() {
        assertEquals(n("0005"), KassenbuchBelegNumbers.next(listOf(n("0004"), n("00x7")), march))
        assertEquals(n("0005"), KassenbuchBelegNumbers.next(listOf(n("00x7"), n("0004"), "2026-03-", n("+9"), n("９")), march))
    }

    @Test
    fun `only non-numeric tails start at 0001`() {
        assertEquals(n("0001"), KassenbuchBelegNumbers.next(listOf(n("00x7"), n("abc"), "2026-03-"), march))
    }

    @Test
    fun `base - past 9999 the text maximum issues 10000 again`() {
        assertEquals(n("10000"), legacyNext(listOf(n("9999")), march))
        assertEquals(n("10000"), legacyNext(listOf(n("9999"), n("10000")), march), "text max is …-9999, so 10000 again")
        assertEquals(n("10000"), legacyNext(listOf(n("9999"), n("10000"), n("10000"), n("10000")), march))
    }

    @Test
    fun `base - a non-numeric tail restarts at 0001`() {
        // '0' (0x30) < 'x' (0x78): the text maximum is …-00x7, whose tail is not a number.
        assertEquals(n("0001"), legacyNext(listOf(n("0004"), n("00x7")), march))
    }

    @Test
    fun `base and new agree on every series of four-digit tails`() {
        assertEquals(KassenbuchBelegNumbers.next(emptyList(), march), legacyNext(emptyList(), march))
        for (top in 0..9999) {
            val series = listOf(top / 3, top, top / 2, (top * 7) % (top + 1)).map { n(it.toString().padStart(4, '0')) }
            assertEquals(legacyNext(series, march), KassenbuchBelegNumbers.next(series, march), "series up to $top")
            assertEquals(legacyNext(series.reversed(), march), KassenbuchBelegNumbers.next(series.reversed(), march), "series up to $top")
        }
    }
}
