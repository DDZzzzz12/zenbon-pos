package org.example.project.features.order.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.order.domain.repository.OrderNumberSequenceRepository

/**
 * [OrderNumberSequenceRepository] on any [DatabaseEngine] through the shared queries (`OrderNumberSequence.sq`),
 * on the caller's transaction. Never opens one.
 */
class OrderNumberSequenceRepositoryImpl(
    engine: DatabaseEngine,
) : OrderNumberSequenceRepository {
    private val queries = EcrDatabases.create(engine.driver).orderNumberSequenceQueries

    override fun find(prefix: String): Long? = queries.find(prefix).executeAsOneOrNull()

    override fun insert(
        prefix: String,
        nextValue: Long,
    ) {
        queries.insert(prefix, nextValue)
    }

    override fun increment(prefix: String): Boolean = queries.increment(prefix).value == 1L

    override fun highestIssued(prefix: String): Long =
        queries
            .maxIssuedNumbers("$prefix-%")
            .executeAsList()
            .mapNotNull { it.substringAfterLast('-').toLongOrNull() }
            .maxOrNull() ?: 0L

    override fun maxOrderId(): Long = queries.maxOrderId().executeAsOne()
}
