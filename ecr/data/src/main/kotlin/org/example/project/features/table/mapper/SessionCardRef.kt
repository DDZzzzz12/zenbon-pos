package org.example.project.features.table.mapper

import kotlinx.datetime.LocalDateTime
import org.example.project.features.table.domain.models.TableSessionRecord

/** The session a table card names: its id, start time (printed with `toString()`) and training flag. */
data class SessionCardRef(
    val id: Long,
    val startTime: LocalDateTime,
    val isTraining: Boolean,
)

/** The card reference of this session. */
fun TableSessionRecord.toCardRef(): SessionCardRef = SessionCardRef(id = id, startTime = startTime, isTraining = isTraining)
