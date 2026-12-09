package org.example.project.features.product.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.product.domain.models.FavouriteProductRecord
import org.example.project.features.product.domain.repository.FavouriteProductRepository
import org.example.project.money.Decimal

/**
 * [FavouriteProductRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`FavouriteProduct.sq`). Never opens a transaction; the calling service owns it.
 *
 * Slots are replaced by delete-then-insert, with no conflict clause and no lock: the Z-Bon lock, held by the only
 * caller, serialises concurrent replacements.
 */
class FavouriteProductRepositoryImpl(
    engine: DatabaseEngine,
) : FavouriteProductRepository {
    private val queries = EcrDatabases.create(engine.driver).favouriteProductQueries

    override fun topOrderedProductIds(limit: Int): List<Long> = queries.topOrderedProductIds(limit.toLong()).executeAsList()

    override fun replaceSlots(
        productIds: List<Long>,
        limit: Int,
    ) {
        queries.deleteSlotsUpTo(limit.toLong())
        productIds.forEachIndexed { index, productId ->
            queries.insertSlot(id = index + 1L, productId = productId, sortingPosition = index.toLong())
        }
    }

    override fun list(): List<FavouriteProductRecord> = queries.selectAll(::toRecord).executeAsList()

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        productId: Long,
        sortingPosition: Long,
        orderCount: Long,
        totalRevenue: Decimal,
        lastPeriodCount: Long,
        lastPeriodRevenue: Decimal,
        calculatedAt: String?,
        periodDays: Long,
    ) = FavouriteProductRecord(
        id = id,
        productId = productId,
        sortingPosition = sortingPosition.toInt(),
        orderCount = orderCount,
        totalRevenue = totalRevenue,
        lastPeriodCount = lastPeriodCount,
        lastPeriodRevenue = lastPeriodRevenue,
        calculatedAt = calculatedAt,
        periodDays = periodDays.toInt(),
    )
}
