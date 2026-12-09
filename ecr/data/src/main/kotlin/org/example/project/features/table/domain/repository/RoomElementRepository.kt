package org.example.project.features.table.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.table.domain.models.RoomElementFilter
import org.example.project.features.table.domain.models.RoomElementRecord
import org.example.project.features.table.domain.models.RoomElementValues

/**
 * Floor-plan elements. Returns records; never opens a transaction (the calling service owns it).
 * A foreign key violation on an unknown location type surfaces as the engine's `FOREIGN_KEY_VIOLATION`.
 */
interface RoomElementRepository {
    /**
     * Elements matching [filter], ordered by id. [limit] applies only when [offset] is null or positive:
     * an `offset` of 0 or below returns every element (the historical page behaviour). A negative [limit] is no limit.
     */
    fun list(
        filter: RoomElementFilter,
        limit: Int?,
        offset: Int?,
    ): List<RoomElementRecord>

    fun findById(id: Long): RoomElementRecord?

    /** Stamps `created_at` and `updated_at` with the current time. */
    fun create(values: RoomElementValues): RoomElementRecord

    /** Writes [values] whole and stamps `updated_at`; null when the element does not exist. */
    fun update(
        id: Long,
        values: RoomElementValues,
    ): RoomElementRecord?

    /** True when a row was deleted. */
    fun delete(id: Long): Boolean

    /** Elements with `updated_at` strictly after [since], ordered by id. */
    fun updatedAfter(since: LocalDateTime): List<RoomElementRecord>
}
