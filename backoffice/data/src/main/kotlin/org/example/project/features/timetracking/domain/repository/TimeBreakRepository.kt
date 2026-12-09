package org.example.project.features.timetracking.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.timetracking.domain.models.TimeBreakRecord
import java.util.UUID

interface TimeBreakRepository {
    /**
     * The breaks of every entry in [ids], keyed by entry id, each list ordered by `break_start, id`. An
     * entry without breaks has no key. Empty input runs no query.
     */
    fun findByEntryIds(ids: Collection<UUID>): Map<UUID, List<TimeBreakRecord>>

    /** The entry's open break (no end); with several, the latest started. */
    fun findOpen(timeEntryId: UUID): TimeBreakRecord?

    fun create(
        timeEntryId: UUID,
        start: LocalDateTime,
        end: LocalDateTime? = null,
    ): TimeBreakRecord

    /** Sets the break's end; false when no break has [id]. */
    fun end(
        id: UUID,
        at: LocalDateTime,
    ): Boolean
}
