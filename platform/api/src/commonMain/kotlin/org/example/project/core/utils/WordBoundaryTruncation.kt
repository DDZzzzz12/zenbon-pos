package org.example.project.core.utils

/** The mark a text cut by [truncateAtWordBoundary] ends with. */
const val TRUNCATION_MARK = "…"

/** Separators left dangling at the end of a cut text, dropped together with the whitespace before the mark. */
private const val DANGLING_SEPARATORS = ",;:-–"

/**
 * This text cut to at most [maxLength] characters, the [TRUNCATION_MARK] included: a text that fits is returned
 * unchanged; a longer one is cut after its last whole word that leaves room for the mark, trailing whitespace and a
 * dangling separator (`,` `;` `:` `-` `–`) dropped, and ends with the mark. A first word longer than the room is cut
 * hard, mid-word, and ends with the mark too.
 *
 * For the stored Kassenbuch `nachricht` (120 characters), which `take(120)` used to cut mid-word.
 */
fun String.truncateAtWordBoundary(maxLength: Int): String {
    require(maxLength >= TRUNCATION_MARK.length) { "maxLength must leave room for the truncation mark: $maxLength" }
    if (length <= maxLength) return this
    val room = maxLength - TRUNCATION_MARK.length
    val head = substring(0, room)
    val wholeWords =
        if (this[room].isWhitespace()) {
            head
        } else {
            val lastSpace = head.indexOfLast { it.isWhitespace() }
            if (lastSpace < 0) "" else head.substring(0, lastSpace)
        }
    val trimmed = wholeWords.trimEnd { it.isWhitespace() || it in DANGLING_SEPARATORS }
    return (trimmed.ifEmpty { head }) + TRUNCATION_MARK
}
