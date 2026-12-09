package org.example.project.features.bill.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.bill.domain.repository.BillNumberSequenceRepository

/**
 * [BillNumberSequenceRepository] on any [DatabaseEngine] through the shared queries (`BillNumberSequence.sq`), on the
 * caller's transaction. Never opens one.
 */
class BillNumberSequenceRepositoryImpl(
    engine: DatabaseEngine,
) : BillNumberSequenceRepository {
    private val queries = EcrDatabases.create(engine.driver).billNumberSequenceQueries

    override fun find(period: String): Long? = queries.find(period).executeAsOneOrNull()

    override fun insert(
        period: String,
        nextValue: Long,
    ) {
        queries.insert(period, nextValue)
    }

    override fun increment(period: String): Boolean = queries.increment(period).value == 1L

    override fun highestIssued(prefix: String): Long? =
        queries
            .issuedInPeriod("$prefix%")
            .executeAsList()
            .mapNotNull { it.substringAfterLast('-').toLongOrNull() }
            .maxOrNull()
}
