package org.example.project.features.product.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Product_extras
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.models.ProductExtrasRecord
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks

/**
 * [ProductExtrasRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`ProductExtras.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class ProductExtrasRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ProductExtrasRepository {
    private val queries = EcrDatabases.create(engine.driver).productExtrasQueries

    override fun list(includeInactive: Boolean): List<ProductExtrasRecord> {
        val rows = if (includeInactive) queries.selectAll() else queries.selectActive()
        return rows.executeAsList().map { it.toRecord() }
    }

    override fun findById(id: Int): ProductExtrasRecord? = queries.selectById(id.toLong()).executeAsOneOrNull()?.toRecord()

    override fun findByIds(ids: Collection<Int>): Map<Int, ProductExtrasRecord> =
        ids
            .map { it.toLong() }
            .readInChunks { chunk -> queries.selectByIds(chunk).executeAsList() }
            .map { it.toRecord() }
            .sortedBy { it.id }
            .associateBy { it.id }

    override fun nameTaken(
        name: String,
        excludeId: Int?,
    ): Boolean {
        val count =
            if (excludeId != null) {
                queries.countByNameExcludingId(name = name, excludedId = excludeId.toLong()).executeAsOne()
            } else {
                queries.countByName(name).executeAsOne()
            }
        return count > 0
    }

    override fun create(change: ProductExtrasChange): ProductExtrasRecord {
        queries.insert(change.name, change.enName, change.chName, change.price, change.isActive, now())
        return reread(engine.sql.lastInsertId().toInt())
    }

    override fun update(
        id: Int,
        change: ProductExtrasChange,
    ): ProductExtrasRecord? {
        if (findById(id) == null) return null
        queries.update(
            name = change.name,
            enName = change.enName,
            chName = change.chName,
            price = change.price,
            isActive = change.isActive,
            updatedAt = now(),
            id = id.toLong(),
        )
        return reread(id)
    }

    override fun deactivate(id: Int): Boolean {
        if (findById(id) == null) return false
        queries.deactivate(updatedAt = now(), id = id.toLong())
        return true
    }

    override fun updatedAfter(since: LocalDateTime): List<ProductExtrasRecord> = queries.selectUpdatedAfter(since = since).executeAsList().map { it.toRecord() }

    override fun deleteAll() {
        queries.deleteAll()
    }

    private fun reread(id: Int): ProductExtrasRecord = checkNotNull(findById(id)) { "Product extra $id vanished after its write" }

    private fun Product_extras.toRecord() =
        ProductExtrasRecord(
            id = id.toInt(),
            name = name,
            enName = en_name,
            chName = ch_name,
            price = price,
            isActive = is_active,
            updatedAt = updated_at,
            linkedProductId = linked_product_id,
        )
}
