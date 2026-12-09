package org.example.project.features.product.domain.repository

import org.example.project.features.product.domain.models.FavouriteProductRecord

/**
 * Favourite-product slots (`favourite_product`, ids 1..limit) and the order-history ranking that fills them.
 * Never opens a transaction; the calling service owns it.
 *
 * There is no upsert and no lock: [replaceSlots] deletes the slots up to the limit and inserts the new
 * ones, and is serialised by the Z-Bon lock, its only caller.
 */
interface FavouriteProductRepository {
    /**
     * The ids of the [limit] most ordered products, highest count first, ties by product id. Counts every
     * order line whose status is not `CANCELLED`.
     */
    fun topOrderedProductIds(limit: Int): List<Long>

    /**
     * Writes [productIds] into slots 1..n (`sorting_position` 0..n-1, analytics columns at their defaults)
     * and clears the slots up to [limit] they do not fill. Slots above [limit] are left untouched.
     */
    fun replaceSlots(
        productIds: List<Long>,
        limit: Int,
    )

    /** Every slot, ordered by `sorting_position`, then id. */
    fun list(): List<FavouriteProductRecord>
}
