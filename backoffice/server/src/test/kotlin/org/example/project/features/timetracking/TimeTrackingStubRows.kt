package org.example.project.features.timetracking

import org.example.project.db.DatabaseEngine
import java.util.UUID

/**
 * Rows in the stub tables the time-tracking tables reference (`employees`, `cost_center`), inserted with
 * plain SQL through the engine's driver: those tables belong to the employee slice, so no backoffice
 * query writes them. Call inside a write transaction.
 */
object TimeTrackingStubRows {
    fun employee(engine: DatabaseEngine): UUID = insertKey(engine, "INSERT INTO employees (employee_id) VALUES (?)")

    fun costCenter(engine: DatabaseEngine): UUID = insertKey(engine, "INSERT INTO cost_center (id) VALUES (?)")

    private fun insertKey(
        engine: DatabaseEngine,
        sql: String,
    ): UUID {
        val id = UUID.randomUUID()
        engine.driver.execute(null, sql, 1) { bindString(0, id.toString()) }
        return id
    }
}
