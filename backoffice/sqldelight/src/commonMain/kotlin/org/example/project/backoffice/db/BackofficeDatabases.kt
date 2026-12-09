package org.example.project.backoffice.db

import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.adapters.UuidTextAdapter

/**
 * Builds a [BackofficeDatabase] with the column adapters its schema needs, for either engine's driver.
 *
 * SQLDelight adds a table's adapter to the generated constructor only once a query reads or writes that
 * table. The adapters are all built here, compile-checked against the schema; [create] passes the ones
 * the constructor asks for, and each store adds its table's adapter (`xxxAdapter = <val>`) when its
 * query file first uses the table. [create] passes the adapters of the tables the query files use so far (export_definition, wage_type, time_entry, time_break, time_approval).
 */
object BackofficeDatabases {
    val exportDefinition =
        Export_definition.Adapter(
            date_fromAdapter = LocalDateTimeTextAdapter,
            date_toAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val timeEntry =
        Time_entry.Adapter(
            idAdapter = UuidTextAdapter,
            employee_idAdapter = UuidTextAdapter,
            dateAdapter = LocalDateTextAdapter,
            clock_inAdapter = LocalDateTimeTextAdapter,
            clock_outAdapter = LocalDateTimeTextAdapter,
            cost_center_idAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val timeBreak =
        Time_break.Adapter(
            idAdapter = UuidTextAdapter,
            time_entry_idAdapter = UuidTextAdapter,
            break_startAdapter = LocalDateTimeTextAdapter,
            break_endAdapter = LocalDateTimeTextAdapter,
        )

    val timeApproval =
        Time_approval.Adapter(
            idAdapter = UuidTextAdapter,
            employee_idAdapter = UuidTextAdapter,
            approved_byAdapter = UuidTextAdapter,
            submitted_atAdapter = LocalDateTimeTextAdapter,
            approved_atAdapter = LocalDateTimeTextAdapter,
        )

    val wageType = Wage_type.Adapter(idAdapter = UuidTextAdapter)

    val employees = Employees.Adapter(employee_idAdapter = UuidTextAdapter)

    val costCenter = Cost_center.Adapter(idAdapter = UuidTextAdapter)

    fun create(driver: SqlDriver): BackofficeDatabase =
        BackofficeDatabase(
            driver = driver,
            export_definitionAdapter = exportDefinition,
            time_approvalAdapter = timeApproval,
            time_breakAdapter = timeBreak,
            time_entryAdapter = timeEntry,
            wage_typeAdapter = wageType,
        )
}
