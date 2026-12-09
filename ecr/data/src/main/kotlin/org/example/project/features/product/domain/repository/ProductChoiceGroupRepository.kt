package org.example.project.features.product.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.product.domain.models.ProductChoiceGroupRecord

/**
 * Choice groups attached to products. Every method runs in the caller's transaction; none opens one.
 * Lists are ordered deterministically on every engine.
 */
interface ProductChoiceGroupRepository {
    /** A product's group ids ordered by `sort_position`, then group id. */
    fun getGroupIdsForProduct(productId: Long): List<Int>

    /** Every link, ordered `product_id, sort_position, group_id`. */
    fun list(): List<ProductChoiceGroupRecord>

    /** One product's links ordered `sort_position, group_id`. */
    fun listForProduct(productId: Long): List<ProductChoiceGroupRecord>

    /** Links with `updated_at` strictly after [since], ordered `updated_at, product_id, group_id`. */
    fun updatedAfter(since: LocalDateTime): List<ProductChoiceGroupRecord>

    /** Replaces the product's set with [groupIdsInOrder] at positions `0..n-1`. */
    fun replaceForProduct(
        productId: Long,
        groupIdsInOrder: List<Int>,
    )

    /**
     * Attaches [groupId] to [productId] if not already present, appending at `MAX(sort_position) + 1`
     * (0 for a product without links). Returns true if a row was inserted, false if it already existed.
     */
    fun attachIfAbsent(
        productId: Long,
        groupId: Int,
    ): Boolean

    /** Removes [groupId] from each of [productIds]; returns how many links were removed (0 for an empty set, without a query). */
    fun deleteForProducts(
        productIds: Collection<Long>,
        groupId: Int,
    ): Int
}
