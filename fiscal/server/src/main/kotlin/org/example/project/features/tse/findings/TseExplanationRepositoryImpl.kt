package org.example.project.features.tse.findings

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseExplanationCategory
import org.example.project.core.domain.enums.tse.TseExplanationSource
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.domain.models.NewTseExplanation
import org.example.project.features.tse.domain.models.TseExplanationRecord
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.fiscal.db.FiscalDatabases

/**
 * [TseExplanationRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Append-only:
 * there is deliberately no update and no delete (design 2026-09-22 D7). Never opens a transaction. [insert]
 * stamps the entry with [clock] and reads the stored row back, so the returned record carries the precision
 * the database kept.
 */
class TseExplanationRepositoryImpl(
    engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : TseExplanationRepository {
    private val sql = engine.sql
    private val queries = FiscalDatabases.create(engine.driver).tseExplanationQueries

    override fun insert(new: NewTseExplanation): TseExplanationRecord {
        queries.insert(
            tseSerialHex = new.tseSerialHex,
            tanrFrom = new.tanrFrom,
            tanrTo = new.tanrTo,
            category = new.category.name,
            text = new.text,
            source = new.source.name,
            createdAt = clock(),
            createdByEmployeeId = new.createdByEmployeeId,
            supersedesId = new.supersedesId,
        )
        val id = sql.lastInsertId()
        return checkNotNull(byId(id)) { "Inserted TSE explanation $id not found" }
    }

    override fun byId(id: Long): TseExplanationRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun isSuperseded(id: Long): Boolean = queries.selectSupersededBy(id).executeAsOneOrNull() != null

    override fun all(): List<TseExplanationRecord> = queries.selectAll(::toRecord).executeAsList()

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        tseSerialHex: String,
        tanrFrom: Long,
        tanrTo: Long,
        category: String,
        text: String,
        source: String,
        createdAt: LocalDateTime,
        createdByEmployeeId: String?,
        supersedesId: Long?,
    ) = TseExplanationRecord(
        id = id,
        tseSerialHex = tseSerialHex,
        tanrFrom = tanrFrom,
        tanrTo = tanrTo,
        category = TseExplanationCategory.valueOf(category),
        text = text,
        source = TseExplanationSource.valueOf(source),
        createdAt = createdAt,
        createdByEmployeeId = createdByEmployeeId,
        supersedesId = supersedesId,
    )
}
