package org.example.project.testutils.seed.services

import org.example.project.core.config.OrderRotationCursorStore
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.data.service.RotationAssignmentServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.inactiveEmployee
import java.util.UUID

// Round-robin rotation fixtures on a TestDbScope (step 5 S4l): the rotation pick as `testRotationAssignmentService`
// built it over the engine, and the pool employees the rotation tests seeded with `Employee.inRotationPool`.

/** `RotationAssignmentServiceImpl` on the scope's engine and [ShopConfigurationManager], as the server wires it. */
fun TestDbScope.rotationAssignmentService(): RotationAssignmentServiceImpl =
    RotationAssignmentServiceImpl(
        employeeRepository = seed.repository(),
        configManager = ShopConfigurationManager,
        permissionGroups = seed.repository(),
        employeeInfoRepository = seed.repository(),
        cursor = OrderRotationCursorStore(engine, seed.repository(), seed.repository()),
        tx = engine.transactor,
    )

/**
 * A cashier `001`-style employee (username `u_<number>`) — or, when not [active], an INACTIVE one — with its rotation
 * pool flag set to [inPool] through `EmployeeRepository.setRotationPool`.
 */
fun TestDbScope.poolEmployee(
    number: String,
    inPool: Boolean = true,
    active: Boolean = true,
): EmployeeRecord {
    val created = if (active) seed.cashier(employeeNumber = number, username = "u_$number") else seed.inactiveEmployee(number, "u_$number")
    return setRotationPool(created.id, inPool)
}

/** Sets employee [id]'s rotation pool flag through the repository; returns the updated record. */
fun TestDbScope.setRotationPool(
    id: UUID,
    inPool: Boolean,
): EmployeeRecord = seed.write { seed.repository<EmployeeRepository>().setRotationPool(id, enabled = inPool) } ?: error("no employee $id")

/**
 * Flags employee [id] in the pool directly on the row, bypassing every service (`EmployeeServiceImpl.setRotationPool`
 * refuses a terminal-role account): the shape the "terminal never picked" tests pin.
 */
fun TestDbScope.flagInPoolOnRow(id: UUID) {
    check(seed.rows.update("employees", mapOf("in_rotation_pool" to true), mapOf("employee_id" to id)) == 1L) { "no employee $id" }
}
