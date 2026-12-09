package org.example.project.features.kassenbuch.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.features.kassenbuch.domain.models.ZBonCloseFacts
import org.example.project.features.kassenbuch.domain.repository.ZBonCloseReader
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.utils.toBigDecimal

/**
 * [ZBonCloseReader] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction:
 * every call runs in the caller's. Id lists are read in chunks of [IN_LIST_CHUNK].
 */
class ZBonCloseReaderImpl(
    engine: DatabaseEngine,
) : ZBonCloseReader {
    private val queries = FiscalDatabases.create(engine.driver).zBonQueries

    override fun numbersOf(zBonIds: Collection<Long>): Map<Long, Long> =
        zBonIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectNumbersByIds(chunk) { zBonId, zbonNummer -> zBonId to zbonNummer }.executeAsList() }
            .toMap()

    override fun latestOfShop(shopId: Long): ZBonCloseFacts? =
        queries
            .selectLatestOfShop(shopId) { zBonId, zbonNummer, endTime, closingBalance ->
                ZBonCloseFacts(zBonId = zBonId, zbonNummer = zbonNummer, endTime = endTime, closingBalance = closingBalance.toBigDecimal())
            }.executeAsOneOrNull()

    override fun anyClosingExists(): Boolean = queries.selectAnyExists().executeAsOneOrNull() != null

    private companion object {
        /** Ids per `IN` list, below every engine's bind-parameter limit. */
        const val IN_LIST_CHUNK = 500
    }
}
