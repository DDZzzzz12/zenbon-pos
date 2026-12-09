package org.example.project.features.table.domain.models

import java.util.UUID

/**
 * The session an `r_table` row points at (`current_table_session_id`), as a table read carries it: whatever
 * its [completed] flag, exactly as the `RTable.currentSession` entity reference did.
 */
data class RTableSessionRef(
    val id: Long,
    val employeeId: UUID,
    val completed: Boolean,
    val isTraining: Boolean,
)
