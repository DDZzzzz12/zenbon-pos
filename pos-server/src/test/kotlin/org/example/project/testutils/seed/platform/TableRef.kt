package org.example.project.testutils.seed.platform

import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.testutils.seed.TestSeed

/**
 * An `r_table` row (step 5 S4g), with the columns the old tests changed on the `RTable` entity: each assignment is one
 * row-builder update, committed at once. [currentSession] is written as the session's id (null frees the link).
 */
class TableRef(
    private val seed: TestSeed,
    val id: Long,
) {
    var currentSession: SessionRef? = null
        set(value) {
            field = value
            set("current_table_session_id", value?.id)
        }

    var tableStatus: TableStatus? = null
        set(value) {
            field = value
            set("table_status", value)
        }

    private fun set(
        column: String,
        value: Any?,
    ) {
        check(seed.rows.update("r_table", mapOf(column to value), mapOf("table_id" to id)) == 1L) { "table $id vanished" }
    }
}
