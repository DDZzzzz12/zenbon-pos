package org.example.project.features.product.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.models.ProductExtrasRecord

/**
 * Product extras on SQL. Methods never open a transaction: the calling service owns it. Validation and
 * the duplicate-name check belong to the service ([nameTaken] is its question), not to the repository.
 */
interface ProductExtrasRepository {
    /** Active extras, or all of them with [includeInactive]; ordered by id. */
    fun list(includeInactive: Boolean): List<ProductExtrasRecord>

    fun findById(id: Int): ProductExtrasRecord?

    /** The known extras among [ids] by id; unknown ids are absent. An empty set runs no query. */
    fun findByIds(ids: Collection<Int>): Map<Int, ProductExtrasRecord>

    /** Whether an extra (active or not) other than [excludeId] already carries [name]. */
    fun nameTaken(
        name: String,
        excludeId: Int? = null,
    ): Boolean

    fun create(change: ProductExtrasChange): ProductExtrasRecord

    /** Writes the whole [change] and stamps `updated_at`; null for an unknown id. */
    fun update(
        id: Int,
        change: ProductExtrasChange,
    ): ProductExtrasRecord?

    /** Soft delete: `is_active = false`, `updated_at` stamped. False for an unknown id. */
    fun deactivate(id: Int): Boolean

    /** Extras (active or not) whose `updated_at` is strictly after [since], ordered by `updated_at`, id. */
    fun updatedAfter(since: LocalDateTime): List<ProductExtrasRecord>

    fun deleteAll()
}
