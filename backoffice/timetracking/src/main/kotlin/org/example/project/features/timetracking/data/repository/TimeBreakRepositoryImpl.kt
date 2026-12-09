package org.example.project.features.timetracking.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.backoffice.db.BackofficeDatabases
import org.example.project.backoffice.db.Time_break
import org.example.project.db.DatabaseEngine
import org.example.project.features.timetracking.domain.models.TimeBreakRecord
import org.example.project.features.timetracking.domain.repository.TimeBreakRepository
import java.util.UUID
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/** [TimeBreakRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction. */
class TimeBreakRepositoryImpl(
    engine: DatabaseEngine,
) : TimeBreakRepository {
    private val queries = BackofficeDatabases.create(engine.driver).timeBreakQueries

    override fun findByEntryIds(ids: Collection<UUID>): Map<UUID, List<TimeBreakRecord>> {
        if (ids.isEmpty()) return emptyMap()
        val breaks =
            ids
                .distinct()
                .chunked(MAX_IDS_PER_QUERY)
                .flatMap { chunk -> queries.selectByEntryIds(chunk.map { it.toKotlinUuid() }).executeAsList() }
                .map { it.toRecord() }
        // Each chunk is ordered by break_start, id and an entry's breaks all sit in one chunk, so grouping
        // keeps that order per entry.
        return breaks.groupBy { it.timeEntryId }
    }

    override fun findOpen(timeEntryId: UUID): TimeBreakRecord? = queries.selectOpen(timeEntryId.toKotlinUuid()).executeAsOneOrNull()?.toRecord()

    override fun create(
        timeEntryId: UUID,
        start: LocalDateTime,
        end: LocalDateTime?,
    ): TimeBreakRecord {
        val id = UUID.randomUUID()
        queries.insert(id.toKotlinUuid(), timeEntryId.toKotlinUuid(), start, end)
        return TimeBreakRecord(id, timeEntryId, start, end)
    }

    override fun end(
        id: UUID,
        at: LocalDateTime,
    ): Boolean = queries.endBreak(at, id.toKotlinUuid()).value > 0L

    private fun Time_break.toRecord() = TimeBreakRecord(id.toJavaUuid(), time_entry_id.toJavaUuid(), break_start, break_end)

    private companion object {
        /** Bound parameters per IN list; well under SQLite's and PostgreSQL's limits. */
        const val MAX_IDS_PER_QUERY = 500
    }
}
