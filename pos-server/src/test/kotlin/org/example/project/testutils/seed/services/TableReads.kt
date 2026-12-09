package org.example.project.testutils.seed.services

import org.example.project.testutils.seed.TestDbScope
import java.util.UUID

// Floor reads for assertions on a TestDbScope (step 5 S4l): what the service tests read off the `RTable`/`TableSession`
// entities (`table.currentSession.employeeId.employeeNumber`, `session.employeeId`), as plain SQL.

/** The current session of table [tableId], or null when the table has none. */
fun TestDbScope.currentSessionId(tableId: Long): Long? =
    sql.rows("SELECT current_table_session_id FROM r_table WHERE table_id = ?", tableId).single()["current_table_session_id"].asLong()

/** The employee number of the owner of table [tableId]'s current session; fails when the table has none. */
fun TestDbScope.currentOwnerNumber(tableId: Long): String =
    checkNotNull(
        sql.string(
            "SELECT e.employee_number FROM r_table t JOIN table_session s ON s.table_session_id = t.current_table_session_id " +
                "JOIN employees e ON e.employee_id = s.employee_id WHERE t.table_id = ?",
            tableId,
        ),
    )

/** The owner of session [sessionId]. */
fun TestDbScope.sessionOwnerId(sessionId: Long): UUID =
    UUID.fromString(sql.string("SELECT employee_id FROM table_session WHERE table_session_id = ?", sessionId))

/** The stored status name of table [tableId] (`FREE`, `OCCUPIED`, …). */
fun TestDbScope.tableStatus(tableId: Long): String? = sql.string("SELECT table_status FROM r_table WHERE table_id = ?", tableId)
