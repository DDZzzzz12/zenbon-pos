package org.example.project.features.zBon.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.utils.TestOnlyApi

/**
 * A closing's booking instant [at], read by `PrerenderedClosing.Binding.bookingInstant` once the closing's Eigenbelege
 * forecast was re-derived at it and found equal to the rendered one (lead ruling 6, (A″)). [ZBonOpening.open], the
 * closing's first insert, takes one, so the compiler holds the comparison before any row is written.
 *
 * The constructor is internal to `:fiscal-server`. [unbound] is the one way to make one elsewhere, for a test that
 * seeds a `zbon` row outside a closing and has no forecast to bind. It is `@TestOnlyApi`, so a main source set
 * that calls it does not compile.
 */
@JvmInline
value class BoundInstant internal constructor(
    val at: LocalDateTime,
) {
    companion object {
        /**
         * An instant bound to no forecast, for test seeding. Never for a closing: a closing takes its instant from
         * `bookingInstant`.
         */
        @TestOnlyApi
        fun unbound(at: LocalDateTime): BoundInstant = BoundInstant(at)
    }
}
