package org.example.project.features.product.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductRecord

/**
 * Products on SQL. Methods never open a transaction: the calling service owns it. Validation, the
 * category check and the duplicate-number check belong to the service ([numberTaken] is its question),
 * not to the repository.
 *
 * Paging is `LIMIT (limit ?: Int.MAX_VALUE) OFFSET offset` over an order with a unique tie-breaker, so
 * consecutive pages neither skip nor repeat a row.
 */
interface ProductRepository {
    /** Products, all or only those whose `is_active` equals [active]; ordered by `category_id`, id. */
    fun list(
        limit: Int?,
        offset: Int,
        active: Boolean?,
    ): List<ProductRecord>

    /** The products (active or not) of category [categoryId], ordered by id. */
    fun listByCategory(
        categoryId: Int,
        limit: Int?,
        offset: Int,
    ): List<ProductRecord>

    /**
     * Products whose number or name contains [term], ignoring ASCII case: the number matches first, then
     * the name-only matches, each tier by id. At most `limit ?: 10` rows after skipping [offset].
     * Inactive products only with [includeInactive].
     */
    fun search(
        term: String,
        limit: Int?,
        offset: Int,
        includeInactive: Boolean,
    ): List<ProductRecord>

    fun findById(id: Long): ProductRecord?

    /** The products among [ids] that exist, keyed by id; an empty [ids] runs no query, a long one is read in chunks of 500. */
    fun findByIds(ids: Collection<Long>): Map<Long, ProductRecord>

    fun findByNumber(productNumber: String): ProductRecord?

    /** Whether a product other than [excludeId] already carries [productNumber]. */
    fun numberTaken(
        productNumber: String,
        excludeId: Long? = null,
    ): Boolean

    /** Inserts [change] (`is_deposit`/`is_deposit_return` false, no `product_code`) and stamps `updated_at`. */
    fun create(change: ProductChange): ProductRecord

    /** Writes the whole [change] and stamps `updated_at`; the deposit flags and code stay. Null for an unknown id. */
    fun update(
        id: Long,
        change: ProductChange,
    ): ProductRecord?

    /** Soft delete: `is_active = false`, `updated_at` stamped. False for an unknown id. */
    fun deactivate(id: Long): Boolean

    /** Whether an order line or a promotion (retired ones included) references product [id]. */
    fun isReferencedByHistory(id: Long): Boolean

    /**
     * Hard delete: removes the product's choice-group links, extras assignments and favourite slot,
     * clears every extra's `linked_product_id` pointing at it, then deletes the row (no foreign key
     * cascades). False for an unknown id.
     */
    fun deleteWithConfiguration(id: Long): Boolean

    /** Products other than vouchers whose `updated_at` is strictly after [since], ordered by `updated_at`, id. */
    fun updatedAfter(since: LocalDateTime): List<ProductRecord>

    /** The ids of category [categoryId]'s products (active or not), ascending. */
    fun idsInCategory(categoryId: Int): List<Long>

    fun count(): Long

    fun deleteAll()
}
