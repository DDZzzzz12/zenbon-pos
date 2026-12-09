package org.example.project.testutils.seed.platform

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.utils.formatter.hashPassword
import java.util.UUID

// Employee fixtures on [TestSeed] (step 5 S4g) for what the old tests wrote on the entity: a PIN, a status.

/** Sets employee [id]'s PIN to [pin] as stored (`EmployeeRepository.updateEmployee`, which keeps it as given). */
fun TestSeed.setPin(
    id: UUID,
    pin: String,
) {
    write { repository<EmployeeRepository>().updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(pin = pin)) } ?: error("no employee $id")
}

/** Sets employee [id]'s employment status ([status] is the enum name, as the update DTO takes it). */
fun TestSeed.setEmploymentStatus(
    id: UUID,
    status: String,
) {
    write { repository<EmployeeRepository>().updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(employmentStatus = status)) }
        ?: error("no employee $id")
}

/**
 * `TestData.createInactiveEmployee`: an INACTIVE TERMINAL_DEVICE employee with a hashed password, in its role's group
 * (`EmployeeRepository.createEmployee`, so the boot defaults must be seeded).
 */
fun TestSeed.inactiveEmployee(
    employeeNumber: String = "INA001",
    username: String = "inactive",
    password: String = TestSeed.DEFAULT_PASSWORD,
): EmployeeRecord {
    val hashed = runBlocking { hashPassword(password) }
    return write {
        repository<EmployeeRepository>().createEmployee(
            EmployeeDto.CreateEmployeeRequestDto(
                username = username,
                password = hashed,
                role = EmployeeRole.TERMINAL_DEVICE.name,
                employmentStatus = "INACTIVE",
            ),
            employeeNumber,
        )
    }
}

/** Puts employee [id] in the rotation pool (`EmployeeRepository.setRotationPool`), as `inRotationPool = true` did. */
fun TestSeed.joinRotationPool(id: UUID) {
    write { repository<EmployeeRepository>().setRotationPool(id, enabled = true) } ?: error("no employee $id")
}

/** The shared login-less terminal-device employee [org.example.project.testutils.seed.BootDefaults] seeds. */
fun TestSeed.terminalDeviceEmployee(): EmployeeRecord = employeeByUsername(TerminalEmployee.USERNAME)

/**
 * `TestData.withRoundRobinAssignment`: [block] with round-robin [enabled], then OFF again in a `finally` (the
 * configuration cache outlives the test's database). Needs the app's Koin on this engine, as [setRoundRobinAssignment].
 */
suspend fun <T> TestSeed.withRoundRobinAssignment(
    enabled: Boolean,
    block: suspend () -> T,
): T {
    setRoundRobinAssignment(enabled)
    try {
        return block()
    } finally {
        setRoundRobinAssignment(false)
    }
}
