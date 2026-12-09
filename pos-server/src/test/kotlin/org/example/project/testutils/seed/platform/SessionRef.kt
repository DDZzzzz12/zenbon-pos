package org.example.project.testutils.seed.platform

import kotlinx.datetime.LocalDateTime
import org.example.project.testutils.seed.TestSeed
import java.util.UUID

/**
 * A `table_session` row (step 5 S4g), with the columns the old tests changed on the `TableSession` entity: each
 * assignment is one row-builder update, committed at once. [employeeId] starts as the owner the session was opened for.
 */
class SessionRef(
    private val seed: TestSeed,
    val id: Long,
    employeeId: UUID,
) {
    var employeeId: UUID = employeeId
        set(value) {
            field = value
            set("employee_id", value)
        }

    var startTime: LocalDateTime? = null
        set(value) {
            field = value
            set("start_time", value)
        }

    var endTime: LocalDateTime? = null
        set(value) {
            field = value
            set("end_time", value)
        }

    var completed: Boolean = false
        set(value) {
            field = value
            set("completed", value)
        }

    var isTraining: Boolean = false
        set(value) {
            field = value
            set("is_training", value)
        }

    private fun set(
        column: String,
        value: Any?,
    ) {
        check(seed.rows.update("table_session", mapOf(column to value), mapOf("table_session_id" to id)) == 1L) { "session $id vanished" }
    }
}
