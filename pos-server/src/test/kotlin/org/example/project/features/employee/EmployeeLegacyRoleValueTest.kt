package org.example.project.features.employee

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.employee.mapper.toEmployeeResponse
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.groupCapabilityResolver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A stored `employees.role` this build no longer spells must not fail the read — and must not gain
 * anything by becoming readable.
 *
 * The defect: `EmployeeTable.role` mapped the column with `enumerationByName`, whose `valueFromDB`
 * throws on an unmatched string. Two retired spellings are still reachable — `TERMINAL` (renamed by
 * V79) and `BASIC_EMPLOYEE` (renamed to `TERMINAL` by V42). In-place upgrades were rewritten by
 * those migrations; a **restore** reloads the archive's rows *after* migrations have run, so
 * neither rewrite reaches a pre-V42/pre-V79 backup. The same hole as the `PRINTERLOCATION` row that
 * 500'd the whole Änderungen screen — but on a column nothing filters out of a query, so one stale
 * row failed login, the staff list, the employee statistics and the `personal` custom export at
 * once.
 *
 * `employees.role` is current state near authorization, so the fix carries a second obligation the
 * `entry_log` one did not: the fallback must never resolve to **more** capability than the row had.
 * The last three tests are that half — capabilities unchanged, none when ungrouped, and no
 * promotion to the shared login-less device principal.
 *
 * The value is a plain `VARCHAR(50)` on every engine, so nothing here is dialect-specific. Was an H2 leg; on TestDb since
 * step 5, through the server's own employee repository (the read the Exposed entity used to do).
 */
@Tag("testdb")
@DisplayName("Legacy employees.role values stay readable and stay powerless")
class EmployeeLegacyRoleValueTest {
    private lateinit var db: TestDbScope
    private lateinit var repository: EmployeeRepository

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        repository = db.seed.repository()
    }

    @AfterEach
    fun tearDown() = db.close()

    /**
     * Rewrites one row's role to a string no enum constant matches.
     *
     * Raw SQL is the only way to reach the fallback: every value writable through the typed column
     * is by definition a name this build knows. An UPDATE rather than an INSERT because it models
     * the real shape exactly — the employee, their group assignment and their credentials all
     * exist; only the spelling of the role is stale, which is what a restored archive leaves behind.
     */
    private fun stampLegacyRole(
        employee: EmployeeRecord,
        legacy: String,
    ) = check(db.seed.rows.update("employees", mapOf("role" to legacy), mapOf("employee_id" to employee.id)) == 1L)

    private fun removeGroup(employeeId: UUID) = db.seed.rows.delete("employee_permission_group", mapOf("employee_id" to employeeId))

    private fun roleOf(id: UUID): EmployeeRole = db.seed.read { repository.getEmployeeById(id)!!.role }

    @Test
    fun `a pre-V79 TERMINAL row reads back instead of throwing`() =
        runBlocking {
            val employee = db.seed.cashier(employeeNumber = "LEG001", username = "legacy-terminal")
            stampLegacyRole(employee, "TERMINAL")

            assertEquals(EmployeeRole.TERMINAL_DEVICE, roleOf(employee.id))
        }

    @Test
    fun `a pre-V42 BASIC_EMPLOYEE row reads back instead of throwing`() =
        runBlocking {
            // The case `RestoreRepairs.normalizeLegacyTerminalRole` deliberately does NOT rewrite.
            val employee = db.seed.cashier(employeeNumber = "LEG002", username = "legacy-basic")
            stampLegacyRole(employee, "BASIC_EMPLOYEE")

            assertEquals(EmployeeRole.TERMINAL_DEVICE, roleOf(employee.id))
        }

    @Test
    fun `a spelling from a future rename degrades instead of throwing`() =
        runBlocking {
            // The durable half: the two above are the spellings we know about; this is the next one.
            val employee = db.seed.cashier(employeeNumber = "LEG003", username = "legacy-future")
            stampLegacyRole(employee, "SOME_FUTURE_RENAME")

            assertEquals(EmployeeRole.TERMINAL_DEVICE, roleOf(employee.id))
        }

    @Test
    fun `one stale row does not fail the whole staff list`() =
        runBlocking {
            // The actual outage shape: `getAllEmployees` has no role filter, so a single unreadable
            // row took down every colleague listed beside it.
            db.seed.cashier(employeeNumber = "LEG010", username = "legacy-neighbour")
            stampLegacyRole(db.seed.cashier(employeeNumber = "LEG011", username = "legacy-basic"), "BASIC_EMPLOYEE")
            stampLegacyRole(db.seed.manager(employeeNumber = "LEG012", username = "legacy-terminal"), "TERMINAL")

            val numbers = db.seed.read { repository.getAllEmployees(100, 0, null).map { it.employeeNumber } }

            assertTrue(numbers.containsAll(listOf("LEG010", "LEG011", "LEG012")), "got $numbers")
        }

    @Test
    fun `the login mapper renders a stale row instead of failing the login`() =
        runBlocking {
            // `EmployeeMapper` reads `role.name`; before the fix this threw, so the employee could
            // not authenticate at all — and neither could anyone whose staff list included them.
            val employee = db.seed.cashier(employeeNumber = "LEG020", username = "legacy-basic")
            stampLegacyRole(employee, "BASIC_EMPLOYEE")

            val dto = db.seed.read { repository.getEmployeeById(employee.id)!!.toEmployeeResponse(permissionGroupCode = null) }

            assertEquals(EmployeeRole.TERMINAL_DEVICE.name, dto.role)
        }

    @Test
    fun `a stale role does not change what the employee may reach`() =
        runBlocking {
            // The role column is NOT the capability authority — `GroupCapabilityResolver` reads
            // `employee_permission_group` by the employee's UUID. So a cashier whose role string went
            // stale still holds exactly a cashier's set: the read fallback lends them nothing, and
            // takes nothing away either.
            val employee = db.seed.cashier(employeeNumber = "LEG030", username = "legacy-basic")
            stampLegacyRole(employee, "BASIC_EMPLOYEE")

            assertEquals(
                CapabilityBundles.forRole(EmployeeRole.CASHIER),
                db.groupCapabilityResolver().forEmployee(employee.id),
            )
        }

    @Test
    fun `a stale role on an ungrouped row carries NO capabilities`() =
        runBlocking {
            // What a restored pre-V85 archive actually leaves: `RestoreRepairs.attachEmployeesToGroups`
            // joins `permission_group ON code = employees.role`, and a legacy spelling matches no
            // code, so the row gets no group at all. It must reach nothing — never the
            // TERMINAL_DEVICE bundle the read maps the string to.
            val employee = db.seed.cashier(employeeNumber = "LEG040", username = "legacy-basic")
            stampLegacyRole(employee, "BASIC_EMPLOYEE")
            removeGroup(employee.id)
            val resolver = db.groupCapabilityResolver()

            assertEquals(emptySet(), resolver.forEmployee(employee.id))
            assertNull(resolver.groupCodeFor(employee.id))
        }

    @Test
    fun `a stale role is not matched by a query for TERMINAL_DEVICE`() =
        runBlocking {
            // `fromDb` is the READ direction only. `BootSeeds.adoptOrCreateTerminalDeviceEmployee`
            // picks the shared login-less station account with `role eq TERMINAL_DEVICE` and then
            // OVERWRITES that row's username and employee number. A pre-V42 `BASIC_EMPLOYEE` row is a
            // person, not a device, so it must stay outside that query — and it does, because the
            // comparison binds the stored string through `toDb` and never runs `fromDb`.
            stampLegacyRole(db.seed.cashier(employeeNumber = "LEG050", username = "legacy-basic"), "BASIC_EMPLOYEE")
            stampLegacyRole(db.seed.cashier(employeeNumber = "LEG051", username = "legacy-terminal"), "TERMINAL")

            // The stored-string comparison the device-account adoption makes (`findOldestByStoredRole`), over every row.
            val matched = db.sql.strings("SELECT employee_number FROM employees WHERE role = ?", EmployeeRole.TERMINAL_DEVICE.name)
            val adopted = db.seed.read { repository.findOldestByStoredRole(EmployeeRole.TERMINAL_DEVICE.name) }?.employeeNumber
            assertFalse(adopted == "LEG050" || adopted == "LEG051", "the adoption query picked a stale person: $adopted")

            assertFalse("LEG050" in matched, "a pre-V42 person must not become the device principal")
            assertFalse("LEG051" in matched, "a pre-V79 row must not become the device principal")
        }
}
