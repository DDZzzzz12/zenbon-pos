package org.example.project.features.table.domain.repository

import org.example.project.features.table.domain.models.LocationTypeChange
import org.example.project.features.table.domain.models.LocationTypeRecord
import org.example.project.features.table.domain.models.NewLocationType

/** Location types. Runs inside the calling service's transaction; never opens one. */
interface LocationTypeRepository {
    /** All rows ordered by `sort_order`, then id. */
    fun getAll(): List<LocationTypeRecord>

    fun getById(id: Long): LocationTypeRecord?

    fun create(new: NewLocationType): LocationTypeRecord

    /** Writes the non-null fields of [change] and stamps `updated_at`; `null` when [id] is unknown. */
    fun update(
        id: Long,
        change: LocationTypeChange,
    ): LocationTypeRecord?

    fun delete(id: Long): Boolean

    fun countTablesUsing(id: Long): Long

    fun countRoomElementsUsing(id: Long): Long

    fun count(): Long

    /** Flags the given rows as system records; returns how many changed (0 for no ids, without a query). */
    fun markSystem(ids: Collection<Long>): Int
}
