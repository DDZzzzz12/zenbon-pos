package org.example.project.features.product.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Product_choice_group
import org.example.project.features.product.domain.models.ProductChoiceGroupRecord
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [ProductChoiceGroupRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`ProductChoiceGroup.sq`). Never opens a transaction; the calling service owns it.
 */
class ProductChoiceGroupRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ProductChoiceGroupRepository {
    private val queries = EcrDatabases.create(engine.driver).productChoiceGroupQueries

    override fun getGroupIdsForProduct(productId: Long): List<Int> = queries.selectGroupIdsForProduct(productId).executeAsList().map { it.toInt() }

    override fun list(): List<ProductChoiceGroupRecord> = queries.selectAll().executeAsList().map { it.toRecord() }

    override fun listForProduct(productId: Long): List<ProductChoiceGroupRecord> = queries.selectForProduct(productId).executeAsList().map { it.toRecord() }

    override fun updatedAfter(since: LocalDateTime): List<ProductChoiceGroupRecord> =
        queries.selectUpdatedAfter(since = since).executeAsList().map {
            it.toRecord()
        }

    override fun replaceForProduct(
        productId: Long,
        groupIdsInOrder: List<Int>,
    ) {
        queries.deleteForProduct(productId)
        val stamp = now()
        groupIdsInOrder.forEachIndexed { index, groupId ->
            queries.insert(productId, groupId.toLong(), index.toLong(), stamp)
        }
    }

    override fun attachIfAbsent(
        productId: Long,
        groupId: Int,
    ): Boolean {
        if (queries.countOne(productId = productId, groupId = groupId.toLong()).executeAsOne() > 0) return false
        val next =
            queries
                .maxSortPosition(productId)
                .executeAsOne()
                .MAX
                ?.plus(1) ?: 0L
        queries.insert(productId, groupId.toLong(), next, now())
        return true
    }

    override fun deleteForProducts(
        productIds: Collection<Long>,
        groupId: Int,
    ): Int {
        if (productIds.isEmpty()) return 0
        val ids = productIds.distinct()
        val removed = queries.countForProducts(productIds = ids, groupId = groupId.toLong()).executeAsOne().toInt()
        queries.deleteForProducts(productIds = ids, groupId = groupId.toLong())
        return removed
    }

    private fun Product_choice_group.toRecord() =
        ProductChoiceGroupRecord(
            productId = product_id,
            groupId = group_id.toInt(),
            sortPosition = sort_position.toInt(),
            updatedAt = updated_at,
        )
}
