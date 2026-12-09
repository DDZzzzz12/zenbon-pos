package org.example.project.features.table.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.room.RoomElementType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Room_element
import org.example.project.features.table.domain.models.RoomElementFilter
import org.example.project.features.table.domain.models.RoomElementRecord
import org.example.project.features.table.domain.models.RoomElementValues
import org.example.project.features.table.domain.repository.RoomElementRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [RoomElementRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (`RoomElement.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class RoomElementRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : RoomElementRepository {
    private val queries = EcrDatabases.create(engine.driver).roomElementQueries

    override fun list(
        filter: RoomElementFilter,
        limit: Int?,
        offset: Int?,
    ): List<RoomElementRecord> {
        val page = ListPage.of(limit, offset)
        return queries
            .selectList(filter.elementType?.name, filter.locationTypeId, page.limit, page.offset)
            .executeAsList()
            .map { it.toRecord() }
    }

    override fun findById(id: Long): RoomElementRecord? = queries.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun create(values: RoomElementValues): RoomElementRecord {
        val stamp = now()
        queries.insert(
            values.elementType.name,
            values.positionX.toDouble(),
            values.positionY.toDouble(),
            values.width.toDouble(),
            values.height.toDouble(),
            values.rotation.toDouble(),
            values.locationTypeId,
            values.metadata,
            stamp,
            stamp,
        )
        return reread(engine.sql.lastInsertId())
    }

    override fun update(
        id: Long,
        values: RoomElementValues,
    ): RoomElementRecord? {
        if (findById(id) == null) return null
        queries.update(
            elementType = values.elementType.name,
            positionX = values.positionX.toDouble(),
            positionY = values.positionY.toDouble(),
            width = values.width.toDouble(),
            height = values.height.toDouble(),
            rotation = values.rotation.toDouble(),
            locationTypeId = values.locationTypeId,
            metadata = values.metadata,
            updatedAt = now(),
            id = id,
        )
        return reread(id)
    }

    override fun delete(id: Long): Boolean = queries.deleteById(id).value > 0

    override fun updatedAfter(since: LocalDateTime): List<RoomElementRecord> = queries.selectUpdatedAfter(since).executeAsList().map { it.toRecord() }

    private fun reread(id: Long): RoomElementRecord = checkNotNull(findById(id)) { "Room element $id vanished after its write" }

    private fun Room_element.toRecord() =
        RoomElementRecord(
            id = element_id,
            elementType = RoomElementType.valueOf(element_type),
            positionX = position_x.toFloat(),
            positionY = position_y.toFloat(),
            width = width.toFloat(),
            height = height.toFloat(),
            rotation = rotation.toFloat(),
            locationTypeId = location_type_id,
            metadata = metadata,
            createdAt = created_at,
            updatedAt = updated_at,
        )
}
