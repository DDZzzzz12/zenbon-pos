package org.example.project.features.product.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Product_extras_assignment
import org.example.project.features.product.domain.models.ProductExtrasAssignment
import org.example.project.features.product.domain.repository.ProductExtrasAssignmentRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [ProductExtrasAssignmentRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`ProductExtrasAssignment.sq`). Never opens a transaction.
 */
class ProductExtrasAssignmentRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ProductExtrasAssignmentRepository {
    private val queries = EcrDatabases.create(engine.driver).productExtrasAssignmentQueries

    override fun list(includeInactive: Boolean?): List<ProductExtrasAssignment> =
        if (includeInactive == true) {
            queries.selectAll().executeAsList().map { it.toAssignment() }
        } else {
            queries.selectOfActiveProducts().executeAsList().map { ProductExtrasAssignment(it.product_id, it.extras_id.toInt()) }
        }

    override fun listForProduct(productId: Long): List<ProductExtrasAssignment> = queries.selectForProduct(productId).executeAsList().map { it.toAssignment() }

    override fun createIfAbsent(
        productId: Long,
        extrasId: Int,
    ): Boolean {
        if (queries.countOne(productId = productId, extrasId = extrasId.toLong()).executeAsOne() > 0) return false
        queries.insert(productId, extrasId.toLong(), now())
        return true
    }

    override fun delete(
        productId: Long,
        extrasId: Int,
    ): Boolean {
        if (queries.countOne(productId = productId, extrasId = extrasId.toLong()).executeAsOne() == 0L) return false
        queries.deleteOne(productId = productId, extrasId = extrasId.toLong())
        return true
    }

    override fun deleteForProducts(
        productIds: Collection<Long>,
        extrasId: Int,
    ): Int {
        if (productIds.isEmpty()) return 0
        val ids = productIds.distinct()
        val removed = queries.countForProducts(productIds = ids, extrasId = extrasId.toLong()).executeAsOne().toInt()
        queries.deleteForProducts(productIds = ids, extrasId = extrasId.toLong())
        return removed
    }

    override fun updatedAfter(since: LocalDateTime): List<ProductExtrasAssignment> =
        queries.selectUpdatedAfter(since = since).executeAsList().map {
            it.toAssignment()
        }

    private fun Product_extras_assignment.toAssignment() = ProductExtrasAssignment(productId = product_id, extrasId = extras_id.toInt())
}
