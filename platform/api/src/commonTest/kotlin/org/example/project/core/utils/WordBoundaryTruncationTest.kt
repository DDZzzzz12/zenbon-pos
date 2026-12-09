package org.example.project.core.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The word-boundary cut of the Kassenbuch `nachricht`. */
class WordBoundaryTruncationTest {
    @Test
    fun aTextThatFitsIsUnchanged() {
        assertEquals("", "".truncateAtWordBoundary(120))
        assertEquals("Kurz", "Kurz".truncateAtWordBoundary(120))
        val exactly = "a".repeat(120)
        assertEquals(exactly, exactly.truncateAtWordBoundary(120))
        assertEquals("ends with a space ", "ends with a space ".truncateAtWordBoundary(18))
    }

    @Test
    fun aLongerTextIsCutAfterItsLastWholeWordAndMarked() {
        assertEquals("eins zwei…", "eins zwei drei".truncateAtWordBoundary(12))
        // The cut falls right before a space: the last word is whole.
        assertEquals("eins zwei…", "eins zwei drei".truncateAtWordBoundary(10))
    }

    @Test
    fun theResultNeverExceedsTheLimit() {
        val text = "Kassenzählung zum 02.03.2026: gezählt 23,90 EUR, Soll 22,00 EUR (Buch 2,00 + Bareinnahmen 22,00 + Einlage 3,00 - Trinkgeld-Auszahlung 5,00)"
        val cut = text.truncateAtWordBoundary(120)
        assertTrue(cut.length <= 120, cut)
        assertEquals("Kassenzählung zum 02.03.2026: gezählt 23,90 EUR, Soll 22,00 EUR (Buch 2,00 + Bareinnahmen 22,00 + Einlage 3,00…", cut)
        for (limit in 1..text.length + 1) {
            val each = text.truncateAtWordBoundary(limit)
            assertTrue(each.length <= limit, "limit $limit: $each")
        }
    }

    @Test
    fun aDanglingSeparatorAndWhitespaceAreDropped() {
        assertEquals("Buch 2,00…", "Buch 2,00, Einlage 3,00".truncateAtWordBoundary(15))
        assertEquals("a…", "a - b c d e f".truncateAtWordBoundary(5))
    }

    @Test
    fun aSingleWordLongerThanTheLimitIsCutHard() {
        assertEquals("abcd…", "abcdefghij".truncateAtWordBoundary(5))
        assertEquals("abcd…", "abcdefghij klm".truncateAtWordBoundary(5))
        // Leading whitespace only before the cut: hard cut too, never a bare mark.
        assertEquals("  ab…", "  abcdefghij".truncateAtWordBoundary(5))
    }

    @Test
    fun theLimitMustLeaveRoomForTheMark() {
        assertEquals("…", "abc".truncateAtWordBoundary(1))
        assertFailsWith<IllegalArgumentException> { "abc".truncateAtWordBoundary(0) }
    }
}
