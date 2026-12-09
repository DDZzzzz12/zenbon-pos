package org.example.project.testutils.seed.routes

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.StartPageTarget
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.platform.firstShopId
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

// Fixtures the route tests (step 5 S4k) took from `TestData` and no shared TestSeed helper covers yet.

/**
 * `TestData.createTerminal`: an active TERMINAL_DEVICE employee `terminal` in its role's group — the weakest principal
 * that still passes JWT validation.
 */
fun TestSeed.terminalPrincipal(
    employeeNumber: String = "TRM001",
    username: String = "terminal",
): EmployeeRecord = employee(EmployeeRole.TERMINAL_DEVICE, employeeNumber, username)

/** `TestData.createFiscalRegisteredTerminal(deviceId, clientId, role)`: idempotent per [deviceId], in [role]. */
fun TestSeed.fiscalTerminalAs(
    deviceId: String,
    clientId: String,
    role: String,
) = SeededTippedDay.fiscalTerminal(this, deviceId, clientId, role)

/** Takes employee [id] out of every permission group (a state no service leaves behind). */
fun TestSeed.removePermissionGroup(id: UUID) {
    rows.delete("employee_permission_group", mapOf("employee_id" to id))
}

/** `TestData.removeTerminalDeviceEmployee`: deletes the shared terminal-device employee the boot defaults seed. */
fun TestSeed.removeTerminalDeviceEmployee() {
    val id = employeeByUsername(TerminalEmployee.USERNAME).id
    rows.delete("employee_permission_group", mapOf("employee_id" to id))
    rows.delete("employees", mapOf("employee_id" to id))
}

/**
 * `TestData.clearWebAccessSettings`: API docs off and no start page on the first shop (one is created when there is
 * none), then the process-wide configuration cache refreshed. Needs the app's Koin on this engine (inside `testDbApp`).
 */
fun TestSeed.clearWebAccessSettings() {
    val shopId = firstShopId()
    setting(shopId, ConfigKey.API_DOCS_ENABLED, false)
    setting(shopId, ConfigKey.START_PAGE_DEFAULT, StartPageTarget.NONE.wire)
    runBlocking { ShopConfigurationManager.refreshConfiguration() }
}

/** Sets employee [id]'s training mode (`EmployeeRepository.updateEmployee`), as the old fixtures did on the entity. */
fun TestSeed.setTrainingMode(
    id: UUID,
    trainingMode: Boolean,
) {
    val employees = repository<EmployeeRepository>()
    write { employees.updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(trainingMode = trainingMode)) } ?: error("no employee $id")
}

/**
 * `TableSession.end()` on the production lifecycle (`TableSessionLifecycle.end`): session [sessionId] completed now with
 * [note], its table reset when it still points at the session or is OCCUPIED.
 */
fun TestSeed.endTableSession(
    sessionId: Long,
    note: String? = null,
) {
    val lifecycle = repository<TableSessionLifecycle>()
    write { lifecycle.end(sessionId, note) }
}

/**
 * The corrupt state the session-repair paths heal: session [sessionId] completed now while its table [tableId] still
 * points at it with [tableStatus]. No production path leaves it, so both rows are written by the row builder.
 */
fun TestSeed.completedButCurrent(
    tableId: Long,
    sessionId: Long,
    tableStatus: TableStatus,
) {
    rows.update("table_session", mapOf("completed" to true, "end_time" to currentTimeStamp()), mapOf("table_session_id" to sessionId))
    rows.update("r_table", mapOf("table_status" to tableStatus, "current_table_session_id" to sessionId), mapOf("table_id" to tableId))
}
