package org.example.project.catalog

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal

/**
 * Framework-free persistence contract for product categories. Ids are [Int]; sort positions are
 * exact [Decimal]s at scale 5 within ±999.99999 (never a `BigDecimal` or `Double`), so every
 * backend returns the same values. Call from inside `org.example.project.db.Transactor.run` (`:platform-db`);
 * writes need `write = true`. The repository never opens a transaction itself.
 */
interface ProductCategoryRepository {
    /** All categories, or only the active ones, ordered by sort position, then name. */
    fun all(includeInactive: Boolean): List<ProductCategoryRecord>

    /** Active categories whose visibility is one of [scopes], in display order; empty [scopes] give none. */
    fun byVisibility(scopes: List<String>): List<ProductCategoryRecord>

    /** The category with [id], active or not, or null. */
    fun byId(id: Int): ProductCategoryRecord?

    /** The category named exactly [name], active or not, or null. */
    fun byName(name: String): ProductCategoryRecord?

    /**
     * Creates a category (or overwrites the one with [ProductCategoryDraft.id] if it exists). A null
     * sort position appends after the last non-system category (1 for the first).
     * @throws IllegalArgumentException on a blank name or a sort position out of range
     * @throws IllegalStateException if the name is taken
     */
    fun create(draft: ProductCategoryDraft): ProductCategoryRecord

    /**
     * Updates the category with [id]; returns null when it does not exist.
     * @throws IllegalArgumentException on a blank name or a sort position out of range
     * @throws IllegalStateException if the name belongs to another category
     */
    fun update(
        id: Int,
        change: ProductCategoryChange,
    ): ProductCategoryRecord?

    /**
     * Soft delete: deactivates the category and bumps its update time.
     * @throws NoSuchElementException if not found
     */
    fun delete(id: Int)

    /** Number of active products in the category. */
    fun countActiveProducts(categoryId: Int): Long

    /** Number of categories, active and inactive (the setup status). */
    fun count(): Long

    /** Hard-deletes every category (the system reset); fails on a category a product still references. */
    fun deleteAll()

    /** Categories updated strictly after [since] (for client sync), excluding the VOUCHER system category. */
    fun updatedAfter(since: LocalDateTime): List<ProductCategoryRecord>

    /**
     * Moves the category to [position]; returns null when [id] does not exist.
     * @throws IllegalArgumentException if [position] is out of range
     */
    fun updateSortPosition(
        id: Int,
        position: Decimal,
    ): ProductCategoryRecord?
}
