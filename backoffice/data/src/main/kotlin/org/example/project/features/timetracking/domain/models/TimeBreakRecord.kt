package org.example.project.features.timetracking.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/** A break inside a time entry, as the repository returns it. An open break has no [breakEnd]. */
data class TimeBreakRecord(
    val id: UUID,
    val timeEntryId: UUID,
    val breakStart: LocalDateTime,
    val breakEnd: LocalDateTime?,
)
