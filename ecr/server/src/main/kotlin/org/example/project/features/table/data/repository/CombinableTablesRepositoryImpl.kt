package org.example.project.features.table.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.table.domain.repository.CombinableTablesRepository
import org.slf4j.LoggerFactory
import kotlin.math.max
import kotlin.math.min

/**
 * [CombinableTablesRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`CombinableTables.sq`). Never opens a transaction; the calling service owns it.
 */
class CombinableTablesRepositoryImpl(
    engine: DatabaseEngine,
) : CombinableTablesRepository {
    private val logger = LoggerFactory.getLogger(CombinableTablesRepositoryImpl::class.java)
    private val queries = EcrDatabases.create(engine.driver).combinableTablesQueries

    override fun getPartners(tableId: Long): List<Long> {
        val asA = queries.selectPartnersAsA(tableId).executeAsList()
        val asB = queries.selectPartnersAsB(tableId).executeAsList()
        return (asA + asB).distinct().sorted()
    }

    override fun getAll(): List<Pair<Long, Long>> = queries.selectAll { a, b -> a to b }.executeAsList()

    override fun getPairsForTables(tableIds: Set<Long>): List<Pair<Long, Long>> {
        if (tableIds.isEmpty()) return emptyList()
        return queries.selectAmong(tableIds, tableIds) { a, b -> a to b }.executeAsList()
    }

    override fun setPartners(
        tableId: Long,
        partnerIds: List<Long>,
    ) {
        logger.debug("setPartners: tableId={}, partners={}", tableId, partnerIds.size)
        removeAllForTable(tableId)
        partnerIds.forEach { partnerId -> queries.insert(min(tableId, partnerId), max(tableId, partnerId)) }
    }

    override fun removeAllForTable(tableId: Long) {
        queries.deleteForTable(tableId)
    }
}
