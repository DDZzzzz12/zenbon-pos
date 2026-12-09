package org.example.project.features.dashboard.presentation.util

import org.example.project.core.data.models.RTable

/**
 * Returns a copy of the list with table [tableId] patched from an SSE table-status
 * update. Non-matching tables are returned unchanged. Fields not carried by the push
 * (seats, position, isActive, locationType) are preserved.
 *
 * A push for a FREE table still names the employee who triggered it (the one who billed or
 * released the last session) and the session it just completed. That is not an owner: a free
 * table has none, and the authoritative table fetch returns none, so the push must not leave
 * the card showing an employee on a table that is no longer occupied.
 */
private const val FREE_STATUS = "FREE"

fun List<RTable>.patchTableStatus(
    tableId: Long,
    status: String,
    openAmount: String?,
    employeeNumber: String?,
    sessionId: Long?,
    isTraining: Boolean,
): List<RTable> =
    map { table ->
        if (table.id != tableId) {
            table
        } else if (status == FREE_STATUS) {
            table.copy(
                tableStatus = status,
                openAmount = null,
                currentEmployeeNumber = null,
                currentSessionId = null,
                isTraining = false,
            )
        } else {
            table.copy(
                tableStatus = status,
                openAmount = openAmount,
                currentEmployeeNumber = employeeNumber,
                currentSessionId = sessionId,
                isTraining = isTraining,
            )
        }
    }
