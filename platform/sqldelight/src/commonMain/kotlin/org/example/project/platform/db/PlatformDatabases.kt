package org.example.project.platform.db

import app.cash.sqldelight.db.SqlDriver
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import org.example.project.db.adapters.DecimalTextAdapter
import org.example.project.db.adapters.InstantTextAdapter
import org.example.project.db.adapters.JsonTextAdapter
import org.example.project.db.adapters.LocalDateTextAdapter
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.adapters.UuidTextAdapter

/**
 * Builds a [PlatformDatabase] with the column adapters its schema needs, for either engine's driver.
 *
 * SQLDelight adds a table's adapter to the generated constructor only once a query reads or writes that
 * table. The adapters are all built here, compile-checked against the schema; [create] passes the ones
 * the constructor asks for, and each store adds its table's adapter (`xxxAdapter = <val>`) when its
 * query file first uses the table.
 */
object PlatformDatabases {
    private val notes = JsonTextAdapter(ListSerializer(String.serializer()))

    val changelogRelease =
        Changelog_release.Adapter(
            release_dateAdapter = LocalDateTimeTextAdapter,
            highlights_enAdapter = notes,
            highlights_deAdapter = notes,
            highlights_zhAdapter = notes,
            known_issues_enAdapter = notes,
            known_issues_deAdapter = notes,
            known_issues_zhAdapter = notes,
            applied_atAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val updateSettings =
        Update_settings.Adapter(
            token_set_atAdapter = InstantTextAdapter,
            last_checked_atAdapter = InstantTextAdapter,
            updated_atAdapter = InstantTextAdapter,
        )

    val scheduledJobs =
        Scheduled_jobs.Adapter(
            idAdapter = UuidTextAdapter,
            next_run_atAdapter = LocalDateTimeTextAdapter,
            last_run_atAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val jobExecutions =
        Job_executions.Adapter(
            idAdapter = UuidTextAdapter,
            job_idAdapter = UuidTextAdapter,
            started_atAdapter = LocalDateTimeTextAdapter,
            finished_atAdapter = LocalDateTimeTextAdapter,
        )

    val refreshTokens =
        Refresh_tokens.Adapter(
            idAdapter = UuidTextAdapter,
            employee_idAdapter = UuidTextAdapter,
            issued_atAdapter = LocalDateTimeTextAdapter,
            expires_atAdapter = LocalDateTimeTextAdapter,
            revoked_atAdapter = LocalDateTimeTextAdapter,
            last_used_atAdapter = LocalDateTimeTextAdapter,
        )

    val employees =
        Employees.Adapter(
            employee_idAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
            last_loginAdapter = LocalDateTimeTextAdapter,
            default_cost_center_idAdapter = UuidTextAdapter,
        )

    private val employeeMoney = DecimalTextAdapter(scale = 2)

    val employeeInfo =
        Employee_info.Adapter(
            employee_idAdapter = UuidTextAdapter,
            date_of_birthAdapter = LocalDateTextAdapter,
            hire_dateAdapter = LocalDateTextAdapter,
            hourly_rateAdapter = employeeMoney,
            salaryAdapter = employeeMoney,
            contracted_hoursAdapter = employeeMoney,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val entryLog =
        Entry_log.Adapter(
            employee_idAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val transactionAuditLog = Transaction_audit_log.Adapter(amount_impactAdapter = DecimalTextAdapter(scale = 2))

    val shopConfiguration =
        Shop_configuration.Adapter(
            value_Adapter = JsonTextAdapter(JsonElement.serializer()),
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val shopInfo = Shop_info.Adapter(create_atAdapter = LocalDateTimeTextAdapter)

    // slice D: terminal
    val terminalPairingCodes =
        Terminal_pairing_codes.Adapter(
            expires_atAdapter = LocalDateTimeTextAdapter,
            consumed_atAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val terminals =
        Terminals.Adapter(
            device_token_expires_atAdapter = LocalDateTimeTextAdapter,
            bound_atAdapter = LocalDateTimeTextAdapter,
            registered_atAdapter = LocalDateTimeTextAdapter,
            last_seen_atAdapter = LocalDateTimeTextAdapter,
        )

    val permissionGroup =
        Permission_group.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val employeePermissionGroup = Employee_permission_group.Adapter(employee_idAdapter = UuidTextAdapter)

    val workSchedules =
        Work_schedules.Adapter(
            idAdapter = UuidTextAdapter,
            employee_idAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    private val costCenter = Cost_center.Adapter(idAdapter = UuidTextAdapter)

    fun create(driver: SqlDriver): PlatformDatabase =
        PlatformDatabase(
            driver = driver,
            changelog_releaseAdapter = changelogRelease,
            update_settingsAdapter = updateSettings,
            scheduled_jobsAdapter = scheduledJobs,
            job_executionsAdapter = jobExecutions,
            refresh_tokensAdapter = refreshTokens,
            employeesAdapter = employees,
            employee_infoAdapter = employeeInfo,
            entry_logAdapter = entryLog,
            transaction_audit_logAdapter = transactionAuditLog,
            shop_configurationAdapter = shopConfiguration,
            shop_infoAdapter = shopInfo,
            // slice D: terminal
            terminal_pairing_codesAdapter = terminalPairingCodes,
            terminalsAdapter = terminals,
            permission_groupAdapter = permissionGroup,
            employee_permission_groupAdapter = employeePermissionGroup,
            work_schedulesAdapter = workSchedules,
            cost_centerAdapter = costCenter,
        )
}
