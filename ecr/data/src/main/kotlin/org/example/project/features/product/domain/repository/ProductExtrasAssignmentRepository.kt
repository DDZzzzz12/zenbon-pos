package org.example.project.features.product.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.product.domain.models.ProductExtrasAssignment

/**
 * Extras assigned to products. Every method runs in the caller's transaction; none opens one.
 * Lists are ordered `product_id, extras_id` (updated-after: `updated_at` first).
 */
interface ProductExtrasAssignmentRepository {
    /** Pairs of active products unless [includeInactive] is true. */
    fun list(includeInactive: Boolean? = null): List<ProductExtrasAssignment>

    fun listForProduct(productId: Long): List<ProductExtrasAssignment>

    /** Stamps `updated_at`; true if a row was inserted, false if the pair already existed. */
    fun createIfAbsent(
        productId: Long,
        extrasId: Int,
    ): Boolean

    /**
     * Detaches one extra from one product.
     *
     * @return false when no such assignment existed. Not-found is the caller's decision to make (a
     *   404), not an exception here: a repository never throws for an absent row.
     */
    fun delete(
        productId: Long,
        extrasId: Int,
    ): Boolean

    /** Detaches [extrasId] from each of [productIds]; returns the count removed (0 for an empty set, without a query). */
    fun deleteForProducts(
        productIds: Collection<Long>,
        extrasId: Int,
    ): Int

    fun updatedAfter(since: LocalDateTime): List<ProductExtrasAssignment>
}
