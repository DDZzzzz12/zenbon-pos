package org.example.project.ecr.db

import kotlinx.datetime.LocalDateTime
import org.example.project.catalog.ProductCategoryChange
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRecord
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.utils.SystemRecords
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.money.Decimal
import org.example.project.money.MoneyRounding

/** The unique key on the category name: `product_category_name_unique` on both engines. */
val CATEGORY_NAME_KEY = UniqueKey("product_category", listOf("name"), "product_category_name_unique")

/**
 * [ProductCategoryRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries, the
 * engine supplies the driver, the error mapping and the id-sequence SQL. Same validation order and
 * messages as before, append rule, scale-5 positions, soft delete.
 *
 * Never opens a transaction: every method must run inside `engine.transactor.run` (writes with
 * `write = true`), which the calling service owns.
 *
 * [now] supplies `updated_at` (truncated here to the column's microseconds). The server passes its
 * shop-timezone clock; the default is the host clock in the host's zone, which is only right when the
 * two agree.
 */
class ProductCategoryRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::systemNow,
) : ProductCategoryRepository {
    private companion object {
        /** `sort_position` is `numeric(8,5)`: absolute values must stay below 1000. */
        val SORT_POSITION_LIMIT = Decimal.parse("1000")

        /** Scale of `sort_position`; values are written at it, so records always carry it. */
        const val SORT_POSITION_SCALE = 5

        /** Highest position the append rule may assign; stays below the system categories (999.98+). */
        val MAX_AUTO_SORT_POSITION = Decimal.parse("998")

        const val NANOS_PER_MICRO = 1_000
    }

    private val db = EcrDatabases.create(engine.driver)
    private val queries = db.productCategoryQueries

    override fun all(includeInactive: Boolean): List<ProductCategoryRecord> {
        val rows = if (includeInactive) queries.selectAll() else queries.selectActive()
        return rows.executeAsList().map { it.toRecord() }
    }

    override fun byVisibility(scopes: List<String>): List<ProductCategoryRecord> {
        if (scopes.isEmpty()) return emptyList()
        return queries.selectActiveByVisibility(scopes).executeAsList().map { it.toRecord() }
    }

    override fun byId(id: Int): ProductCategoryRecord? = queries.selectById(id.toLong()).executeAsOneOrNull()?.toRecord()

    override fun byName(name: String): ProductCategoryRecord? = queries.selectByName(name).executeAsOneOrNull()?.toRecord()

    override fun create(draft: ProductCategoryDraft): ProductCategoryRecord {
        require(draft.name.isNotBlank()) { "name is required" }
        requireNameFree(draft.name, exceptId = null)

        val existing = draft.id?.let(::byId)
        val sortPosition = draft.sortPosition?.let(::validSortPosition) ?: nextAutoSortPosition()

        val id =
            translatingNameViolation(draft.name) {
                if (existing != null) {
                    overwrite(existing.id, draft.toChange(sortPosition), draft.visibility)
                    existing.id
                } else {
                    insert(draft, sortPosition)
                }
            }
        return reread(id)
    }

    override fun update(
        id: Int,
        change: ProductCategoryChange,
    ): ProductCategoryRecord? {
        require(change.name.isNotBlank()) { "name is required" }
        val current = byId(id) ?: return null
        requireNameFree(change.name, exceptId = id)

        val sortPosition = change.sortPosition?.let(::validSortPosition) ?: current.sortPosition
        val visibility = change.visibility ?: current.visibility
        translatingNameViolation(change.name) { overwrite(id, change.copy(sortPosition = sortPosition), visibility) }
        return reread(id)
    }

    override fun count(): Long = queries.countAll().executeAsOne()

    override fun deleteAll() {
        queries.deleteAll()
    }

    override fun delete(id: Int) {
        if (byId(id) == null) throw NoSuchElementException("ProductCategory not found: $id")
        queries.deactivate(updatedAt = timestamp(), id = id.toLong())
    }

    override fun countActiveProducts(categoryId: Int): Long = db.productQueries.countActiveInCategory(categoryId.toLong()).executeAsOne()

    override fun updatedAfter(since: LocalDateTime): List<ProductCategoryRecord> =
        queries
            .selectUpdatedAfter(since = since, excludedName = SystemRecords.VOUCHER_CATEGORY_NAME)
            .executeAsList()
            .map { it.toRecord() }

    override fun updateSortPosition(
        id: Int,
        position: Decimal,
    ): ProductCategoryRecord? {
        val sortPosition = validSortPosition(position)
        if (byId(id) == null) return null
        queries.updateSortPosition(sortPosition = sortPosition, updatedAt = timestamp(), id = id.toLong())
        return reread(id)
    }

    /** Rounds to the column's scale, then range-checks what would actually be stored. */
    private fun validSortPosition(requested: Decimal): Decimal {
        val scaled = requested.setScale(SORT_POSITION_SCALE, MoneyRounding.HALF_UP)
        require(scaled.abs() < SORT_POSITION_LIMIT) { "sortOrder must be between -999.99999 and 999.99999" }
        return scaled
    }

    private fun requireNameFree(
        name: String,
        exceptId: Int?,
    ) {
        val owner = queries.selectByName(name).executeAsOneOrNull()
        check(owner == null || owner.id.toInt() == exceptId) { "Duplicate category name: $name" }
    }

    /** Next position after the last non-system category (or 1), capped below the system categories. */
    private fun nextAutoSortPosition(): Decimal {
        val last =
            queries
                .selectLastSortPositionExcluding(SystemRecords.CATEGORY_NAMES)
                .executeAsOneOrNull()
        val next = last?.let { it + Decimal.ONE } ?: Decimal.ONE
        return minOf(next, MAX_AUTO_SORT_POSITION).setScale(SORT_POSITION_SCALE, MoneyRounding.HALF_UP)
    }

    /** Inserts a new row and returns its id, read back by the (unique) name. */
    private fun insert(
        draft: ProductCategoryDraft,
        sortPosition: Decimal,
    ): Int {
        val explicitId = draft.id
        if (explicitId == null) {
            queries.insert(
                name = draft.name,
                en_name = draft.enName,
                ch_name = draft.chName,
                description = draft.description,
                is_active = draft.isActive,
                sort_position = sortPosition,
                updated_at = timestamp(),
                visibility = draft.visibility,
            )
        } else {
            queries.insertWithId(
                id = explicitId.toLong(),
                name = draft.name,
                en_name = draft.enName,
                ch_name = draft.chName,
                description = draft.description,
                is_active = draft.isActive,
                sort_position = sortPosition,
                updated_at = timestamp(),
                visibility = draft.visibility,
            )
            engine.sql.resyncIdSequence("product_category", "id")
        }
        return queries.selectIdByName(draft.name).executeAsOne().toInt()
    }

    private fun overwrite(
        id: Int,
        change: ProductCategoryChange,
        visibility: String,
    ) {
        queries.update(
            name = change.name,
            enName = change.enName,
            chName = change.chName,
            description = change.description,
            isActive = change.isActive,
            sortPosition = requireNotNull(change.sortPosition),
            visibility = visibility,
            updatedAt = timestamp(),
            id = id.toLong(),
        )
    }

    /**
     * A unique violation on the name — a concurrent writer that passed the same pre-check — surfaces
     * as the pre-check's exception. On SQLite, whose write transactions are serialised, it is a
     * backstop only; on PostgreSQL it is how the losers of a race find out.
     */
    private fun <T> translatingNameViolation(
        name: String,
        write: () -> T,
    ): T =
        try {
            write()
        } catch (e: Exception) {
            if (engine.errors.violates(e, CATEGORY_NAME_KEY)) throw IllegalStateException("Duplicate category name: $name", e)
            throw e
        }

    private fun reread(id: Int): ProductCategoryRecord = checkNotNull(byId(id)) { "ProductCategory vanished after write: $id" }

    /** [now]'s time, truncated to the microsecond the column keeps. */
    private fun timestamp(): LocalDateTime {
        val t = now()
        return LocalDateTime(t.year, t.month, t.day, t.hour, t.minute, t.second, t.nanosecond / NANOS_PER_MICRO * NANOS_PER_MICRO)
    }

    private fun ProductCategoryDraft.toChange(sortPosition: Decimal) =
        ProductCategoryChange(
            name = name,
            enName = enName,
            chName = chName,
            description = description,
            isActive = isActive,
            sortPosition = sortPosition,
            visibility = visibility,
        )

    private fun Product_category.toRecord(): ProductCategoryRecord =
        ProductCategoryRecord(
            id = id.toInt(),
            name = name,
            enName = en_name,
            chName = ch_name,
            description = description,
            isActive = is_active,
            sortPosition = sort_position,
            updatedAt = updated_at,
            visibility = visibility,
        )
}
