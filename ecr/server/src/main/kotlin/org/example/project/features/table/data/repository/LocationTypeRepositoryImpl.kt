package org.example.project.features.table.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Location_types
import org.example.project.features.table.domain.models.LocationTypeChange
import org.example.project.features.table.domain.models.LocationTypeRecord
import org.example.project.features.table.domain.models.NewLocationType
import org.example.project.features.table.domain.repository.LocationTypeRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [LocationTypeRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`LocationType.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class LocationTypeRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : LocationTypeRepository {
    private val queries = EcrDatabases.create(engine.driver).locationTypeQueries

    override fun getAll(): List<LocationTypeRecord> = queries.selectAll().executeAsList().map { it.toRecord() }

    override fun getById(id: Long): LocationTypeRecord? = queries.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun create(new: NewLocationType): LocationTypeRecord {
        val stamp = now()
        queries.insert(
            new.name,
            new.englishName,
            new.chineseName,
            new.isVirtual,
            new.isTakeaway,
            new.sortOrder.toLong(),
            new.isSystem,
            stamp,
            stamp,
        )
        return reread(engine.sql.lastInsertId())
    }

    override fun update(
        id: Long,
        change: LocationTypeChange,
    ): LocationTypeRecord? {
        if (getById(id) == null) return null
        queries.update(
            name = change.name,
            englishName = change.englishName,
            chineseName = change.chineseName,
            isVirtual = change.isVirtual,
            isTakeaway = change.isTakeaway,
            sortOrder = change.sortOrder?.toLong(),
            updatedAt = now(),
            id = id,
        )
        return reread(id)
    }

    override fun delete(id: Long): Boolean = queries.deleteById(id).value > 0

    override fun countTablesUsing(id: Long): Long = queries.countTablesUsing(id).executeAsOne()

    override fun countRoomElementsUsing(id: Long): Long = queries.countRoomElementsUsing(id).executeAsOne()

    override fun count(): Long = queries.countAll().executeAsOne()

    override fun markSystem(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        return queries.markSystem(ids).value.toInt()
    }

    private fun reread(id: Long): LocationTypeRecord = checkNotNull(getById(id)) { "Location type $id vanished after its write" }

    private fun Location_types.toRecord() =
        LocationTypeRecord(
            id = id,
            name = name,
            englishName = english_name,
            chineseName = chinese_name,
            isVirtual = is_virtual,
            isTakeaway = is_takeaway,
            sortOrder = sort_order.toInt(),
            isSystem = is_system,
            createdAt = created_at,
            updatedAt = updated_at,
        )
}
