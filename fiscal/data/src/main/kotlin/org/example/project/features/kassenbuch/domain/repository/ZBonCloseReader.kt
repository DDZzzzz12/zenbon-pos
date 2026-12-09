package org.example.project.features.kassenbuch.domain.repository

import org.example.project.features.kassenbuch.domain.models.ZBonCloseFacts

/**
 * A narrow read of the `zbon` table for the Kassenbuch exports and the close status of the fiscal book: the Z-Bon
 * number and the closing facts, nothing else. The Z-Bon aggregate's own repository will absorb it. Every member is
 * non-suspend and runs on the caller's transaction.
 */
interface ZBonCloseReader {
    /** The `zbon_nummer` of each Z-Bon among [zBonIds] that exists, keyed by Z-Bon id. */
    fun numbersOf(zBonIds: Collection<Long>): Map<Long, Long>

    /**
     * The Z-Bon of shop [shopId] with the highest `zbon_nummer`, or null when the shop has none. A Z-Bon is scoped to
     * its shop, not to a cash book: there is one fiscal book per shop, so this is that book's last close.
     * `uq_zbon_shop_nummer` makes the number unique per shop; the id descending tie-break only keeps the read
     * deterministic.
     */
    fun latestOfShop(shopId: Long): ZBonCloseFacts?

    /** True when any shop has a Z-Bon: whether a closing has ever happened on this install. */
    fun anyClosingExists(): Boolean
}
