package org.example.project.features.product.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks

/**
 * [ProductRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`Product.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `updated_at`; the column adapter truncates it to the microsecond the column keeps.
 * Every product read shares one projection, so [toRecord] maps them all.
 */
class ProductRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ProductRepository {
    private val queries = EcrDatabases.create(engine.driver).productQueries

    override fun list(
        limit: Int?,
        offset: Int,
        active: Boolean?,
    ): List<ProductRecord> {
        val pageSize = pageSize(limit)
        val page = offset.toLong()
        val rows =
            when (active) {
                null -> queries.selectPage(pageSize, page, ::toRecord)
                true -> queries.selectActivePage(pageSize, page, ::toRecord)
                false -> queries.selectInactivePage(pageSize, page, ::toRecord)
            }
        return rows.executeAsList()
    }

    override fun listByCategory(
        categoryId: Int,
        limit: Int?,
        offset: Int,
    ): List<ProductRecord> = queries.selectCategoryPage(categoryId.toLong(), pageSize(limit), offset.toLong(), ::toRecord).executeAsList()

    /**
     * Two tiers over a window of `offset + (limit ?: 10)` rows, the offset dropped afterwards: the number
     * matches, then (only when they came back short of the window, i.e. complete) the name-only matches.
     */
    override fun search(
        term: String,
        limit: Int?,
        offset: Int,
        includeInactive: Boolean,
    ): List<ProductRecord> {
        val pattern = "%${term.lowercase()}%"
        val window = offset + (limit ?: DEFAULT_SEARCH_LIMIT)
        val byNumber =
            if (includeInactive) {
                queries.searchByNumber(pattern, window.toLong(), ::toRecord)
            } else {
                queries.searchActiveByNumber(pattern, window.toLong(), ::toRecord)
            }.executeAsList()
        if (byNumber.size >= window) return byNumber.drop(offset)

        val remaining = (window - byNumber.size).toLong()
        val byName =
            if (includeInactive) {
                queries.searchByNameOnly(pattern, remaining, ::toRecord)
            } else {
                queries.searchActiveByNameOnly(pattern, remaining, ::toRecord)
            }.executeAsList()
        return (byNumber + byName).drop(offset)
    }

    override fun findById(id: Long): ProductRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, ProductRecord> {
        if (ids.isEmpty()) return emptyMap()
        return ids.readInChunks { chunk -> queries.selectByIds(chunk, ::toRecord).executeAsList() }.associateBy { it.id }
    }

    override fun findByNumber(productNumber: String): ProductRecord? = queries.selectByNumber(productNumber, ::toRecord).executeAsOneOrNull()

    override fun numberTaken(
        productNumber: String,
        excludeId: Long?,
    ): Boolean {
        val count =
            if (excludeId != null) {
                queries.countByNumberExcludingId(productNumber = productNumber, excludedId = excludeId).executeAsOne()
            } else {
                queries.countByNumber(productNumber).executeAsOne()
            }
        return count > 0
    }

    override fun create(change: ProductChange): ProductRecord {
        queries.insert(
            productNumber = change.productNumber,
            name = change.name,
            enName = change.enName,
            chName = change.chName,
            description = change.description,
            price = change.price,
            categoryId = change.categoryId.toLong(),
            productType = change.productType.name,
            isActive = change.isActive,
            updatedAt = now(),
            allowCustomPrice = change.allowCustomPrice,
            imageUrl = change.imageUrl,
            pfandTypeId = change.pfandTypeId,
        )
        return checkNotNull(findByNumber(change.productNumber)) { "Product ${change.productNumber} vanished after its insert" }
    }

    override fun update(
        id: Long,
        change: ProductChange,
    ): ProductRecord? {
        if (findById(id) == null) return null
        queries.update(
            productNumber = change.productNumber,
            name = change.name,
            enName = change.enName,
            chName = change.chName,
            description = change.description,
            price = change.price,
            categoryId = change.categoryId.toLong(),
            productType = change.productType.name,
            isActive = change.isActive,
            updatedAt = now(),
            allowCustomPrice = change.allowCustomPrice,
            imageUrl = change.imageUrl,
            pfandTypeId = change.pfandTypeId,
            id = id,
        )
        return checkNotNull(findById(id)) { "Product $id vanished after its update" }
    }

    override fun deactivate(id: Long): Boolean {
        if (findById(id) == null) return false
        queries.deactivate(updatedAt = now(), id = id)
        return true
    }

    override fun isReferencedByHistory(id: Long): Boolean =
        queries.selectOrderLineOf(id).executeAsOneOrNull() != null ||
            queries.selectPromotionOf(id).executeAsOneOrNull() != null

    override fun deleteWithConfiguration(id: Long): Boolean {
        if (findById(id) == null) return false
        queries.deleteChoiceGroupLinksOf(id)
        queries.deleteExtrasAssignmentsOf(id)
        queries.deleteFavouritesOf(id)
        queries.unlinkExtrasFrom(id)
        queries.deleteById(id)
        return true
    }

    override fun updatedAfter(since: LocalDateTime): List<ProductRecord> = queries.selectUpdatedAfter(since, ::toRecord).executeAsList()

    override fun idsInCategory(categoryId: Int): List<Long> = queries.selectIdsInCategory(categoryId.toLong()).executeAsList()

    override fun count(): Long = queries.countAll().executeAsOne()

    override fun deleteAll() {
        queries.deleteAll()
    }

    private fun pageSize(limit: Int?): Long = (limit ?: Int.MAX_VALUE).toLong()

    /** The shared projection of every product read, in its column order. */
    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        productNumber: String,
        name: String,
        enName: String?,
        chName: String?,
        description: String?,
        price: Decimal,
        categoryId: Long,
        categoryName: String,
        productType: String,
        code: String?,
        isActive: Boolean,
        updatedAt: LocalDateTime,
        isDeposit: Boolean,
        isDepositReturn: Boolean,
        allowCustomPrice: Boolean,
        imageUrl: String?,
        pfandTypeId: Long?,
        pfandTypeName: String?,
    ) = ProductRecord(
        id = id,
        productNumber = productNumber,
        name = name,
        enName = enName,
        chName = chName,
        description = description,
        price = price,
        categoryId = categoryId.toInt(),
        categoryName = categoryName,
        productType = ProductType.valueOf(productType),
        code = code,
        isActive = isActive,
        updatedAt = updatedAt,
        isDeposit = isDeposit,
        isDepositReturn = isDepositReturn,
        allowCustomPrice = allowCustomPrice,
        imageUrl = imageUrl,
        pfandTypeId = pfandTypeId,
        pfandTypeName = pfandTypeName,
    )

    private companion object {
        /** Today's search page size when the caller names none. */
        const val DEFAULT_SEARCH_LIMIT = 10
    }
}
