package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * Which of a shop's Kassenbuch entries a date-range read returns: those created in
 * [[fromInclusive], [toExclusive]) (`created_at`, the TSE-attested time, never the typed `beleg_datum`).
 *
 * [cashBookIds] = null means all of the shop's books; an empty list means none (zero entries, never "all books").
 * A book of another shop matches nothing: the shop predicate applies on top. [unlinkedOnly] keeps only entries
 * without a linked document.
 */
data class KassenbuchEntryFilter(
    val shopId: Long,
    val cashBookIds: List<Long>?,
    val fromInclusive: LocalDateTime,
    val toExclusive: LocalDateTime,
    val unlinkedOnly: Boolean,
)
