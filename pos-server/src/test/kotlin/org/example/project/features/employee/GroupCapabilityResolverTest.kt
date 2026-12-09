package org.example.project.features.employee

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.data.service.GroupCapabilityResolver
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.groupCapabilityResolver
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import kotlin.test.assertEquals

/** On TestDb: one database for the class, as the H2 version shared one. */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("GroupCapabilityResolver")
class GroupCapabilityResolverTest {
    private lateinit var db: TestDbScope
    private lateinit var resolver: GroupCapabilityResolver

    @BeforeAll
    fun setUp() {
        db = TestDbScope.open()
        resolver = db.groupCapabilityResolver()
    }

    @AfterAll
    fun tearDown() {
        db.close()
    }

    /** Moves the employee into [role]'s group (`EmployeeRepository.setPermissionGroupByCode`, the explicit assignment). */
    private fun reassign(
        employeeId: UUID,
        role: EmployeeRole,
    ) = check(db.seed.write { db.seed.repository<EmployeeRepository>().setPermissionGroupByCode(employeeId, role.name) }) { "no group ${role.name}" }

    /** Takes the employee out of every group, a state no repository produces (a mis-migrated row). */
    private fun removeGroup(employeeId: UUID) = db.seed.rows.delete("employee_permission_group", mapOf("employee_id" to employeeId))

    @Test
    fun `resolves an employee to their group's capabilities`() =
        runBlocking {
            val id = db.seed.manager(employeeNumber = "RES001", username = "res-mgr").id
            assertEquals(CapabilityBundles.forRole(EmployeeRole.MANAGER), resolver.forEmployee(id))
        }

    @Test
    fun `an employee with no group resolves to the empty set, never a default`() =
        runBlocking {
            // Fails CLOSED on purpose. Falling back to a role-derived default would hand a
            // mis-migrated employee somebody else's access, which is worse than a visible 403.
            val id = db.seed.cashier(employeeNumber = "RES002", username = "res-nogroup").id
            removeGroup(id)
            resolver.invalidate(id)
            assertEquals(emptySet(), resolver.forEmployee(id))
        }

    @Test
    fun `invalidate makes the next resolve see a changed group`() =
        runBlocking {
            val id = db.seed.cashier(employeeNumber = "RES003", username = "res-invalidate").id
            assertEquals(CapabilityBundles.forRole(EmployeeRole.CASHIER), resolver.forEmployee(id))

            reassign(id, EmployeeRole.MANAGER)
            resolver.invalidate(id)

            assertEquals(CapabilityBundles.forRole(EmployeeRole.MANAGER), resolver.forEmployee(id))
        }

    @Test
    fun `without invalidate the cache keeps the old set`() =
        runBlocking {
            // Pins the contract that makes invalidation MANDATORY rather than a nicety. This is
            // exactly the bug TerminalCapabilityResolver shipped once: a revoked station kept
            // resolving its stale capability until process restart.
            val id = db.seed.cashier(employeeNumber = "RES004", username = "res-stale").id
            resolver.forEmployee(id)

            reassign(id, EmployeeRole.MANAGER)

            assertEquals(CapabilityBundles.forRole(EmployeeRole.CASHIER), resolver.forEmployee(id))
        }

    @Test
    fun `invalidateAll drops every entry`() =
        runBlocking {
            val id = db.seed.cashier(employeeNumber = "RES005", username = "res-all").id
            resolver.forEmployee(id)

            reassign(id, EmployeeRole.MANAGER)
            resolver.invalidateAll()

            assertEquals(CapabilityBundles.forRole(EmployeeRole.MANAGER), resolver.forEmployee(id))
        }
}
