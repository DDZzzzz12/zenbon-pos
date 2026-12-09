package org.example.project.features.employee

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.insertEmployee
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.employee.data.repository.PermissionGroupRepositoryImpl
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [EmployeeRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the platform schema per test through [newEngine]. The four role groups are seeded with the real
 * [PermissionGroupRepositoryImpl.reconcileSystemGroup]; raw rows (legacy role strings, personnel records)
 * are inserted with raw SQL. Every call runs inside the engine's own write transaction.
 */
abstract class EmployeeRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: EmployeeRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = EmployeeRepositoryImpl(engine)
        val groups = PermissionGroupRepositoryImpl(engine)
        write {
            listOf(EmployeeRole.ADMIN, EmployeeRole.MANAGER, EmployeeRole.CASHIER, EmployeeRole.TERMINAL_DEVICE).forEach {
                groups.reconcileSystemGroup(it.name, "Group ${it.name}", null, emptySet())
            }
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun exec(sql: String) = write { engine.driver.execute(null, sql, 0) }

    private fun queryString(sql: String): String? =
        write {
            engine.driver
                .executeQuery(
                    null,
                    sql,
                    { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
                    0,
                ).value
        }

    private fun request(
        username: String = "ada",
        role: String = "CASHIER",
        password: String = "hashed-secret",
        pin: String? = "1234",
        notes: String? = "first notes",
        languagePreference: String = "en",
        employmentStatus: String = "ACTIVE",
        trainingMode: Boolean = false,
        personnelNumber: String? = null,
    ) = EmployeeDto.CreateEmployeeRequestDto(
        username = username,
        password = password,
        role = role,
        pin = pin,
        notes = notes,
        languagePreference = languagePreference,
        employmentStatus = employmentStatus,
        trainingMode = trainingMode,
        personnelNumber = personnelNumber,
    )

    private fun create(
        username: String = "ada",
        number: String = "K001",
        role: String = "CASHIER",
        employmentStatus: String = "ACTIVE",
    ): EmployeeRecord = write { repository.createEmployee(request(username = username, role = role, employmentStatus = employmentStatus), number) }

    /** A raw row with [role] stored verbatim and the seed's fixed timestamps. */
    private fun seed(
        username: String,
        number: String,
        role: String = "CASHIER",
        status: String = "ACTIVE",
        pooled: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        write { insertEmployee(engine.driver, id, username, number, role) }
        if (status != "ACTIVE") exec("UPDATE employees SET employment_status = '$status' WHERE employee_id = '$id'")
        if (pooled) exec("UPDATE employees SET in_rotation_pool = TRUE WHERE employee_id = '$id'")
        return id
    }

    private fun storedRoleOf(id: UUID) = queryString("SELECT role FROM employees WHERE employee_id = '$id'")

    private fun read(id: UUID) = assertNotNull(write { repository.getEmployeeById(id) })

    // --- create ---

    @Test
    fun `createEmployee stores every field and puts the employee in the role's group`() {
        val created =
            write {
                repository.createEmployee(
                    request(languagePreference = "en", personnelNumber = "  ", trainingMode = true),
                    "K001",
                )
            }

        val found = read(created.id)
        assertEquals(created, found)
        assertEquals("ada", found.username)
        assertEquals("hashed-secret", found.passwordHash)
        assertEquals("K001", found.employeeNumber)
        assertEquals(EmploymentStatus.ACTIVE, found.employmentStatus)
        assertEquals(EmployeeRole.CASHIER, found.role)
        assertEquals("1234", found.pin)
        assertEquals("first notes", found.notes)
        assertEquals("EN", found.languagePreference)
        assertTrue(found.trainingMode)
        assertNull(found.personnelNumber)
        assertFalse(found.inRotationPool)
        assertNull(found.infoId)
        assertNull(found.lastLogin)
        assertNull(found.defaultCostCenterId)
        assertEquals(found.createdAt, found.updatedAt)
        assertEquals("CASHIER", write { repository.getPermissionGroupCode(found.id) })
    }

    @Test
    fun `createEmployee trims the personnel number`() {
        val created = write { repository.createEmployee(request(personnelNumber = " P-7 "), "K001") }
        assertEquals("P-7", created.personnelNumber)
    }

    @Test
    fun `createEmployee with a role whose group is missing throws and writes nothing`() {
        exec("DELETE FROM permission_group_capability")
        exec("DELETE FROM permission_group WHERE code = 'MANAGER'")

        val error = assertFailsWith<IllegalStateException> { create(role = "MANAGER", number = "M001") }

        assertEquals(
            "No permission_group with code 'MANAGER'. Seeding did not run — every employee in this group would " +
                "silently hold no capabilities.",
            error.message,
        )
        assertNull(write { repository.getEmployeeByUsername("ada") })
    }

    @Test
    fun `lookups by username and number are exact and null when absent`() {
        val created = create()
        assertEquals(created.id, write { repository.getEmployeeByUsername("ada") }?.id)
        assertNull(write { repository.getEmployeeByUsername("ADA") })
        assertEquals(created.id, write { repository.getEmployeeByEmployeeNumber("K001") }?.id)
        assertNull(write { repository.getEmployeeByEmployeeNumber("K002") })
        assertNull(write { repository.getEmployeeById(UUID.randomUUID()) })
    }

    // --- number allocation ---

    @Test
    fun `getNextEmployeeNumber starts at 001 and follows the highest number`() {
        assertEquals("K001", write { repository.getNextEmployeeNumber("K") })
        seed("a", "K001")
        seed("b", "K002")
        seed("c", "M007")
        assertEquals("K003", write { repository.getNextEmployeeNumber("K") })
        assertEquals("M008", write { repository.getNextEmployeeNumber("M") })
    }

    @Test
    fun `getNextEmployeeNumber takes the numeric maximum so K1000 outranks K999`() {
        seed("a", "K999")
        seed("b", "K1000")
        seed("c", "K-1005")
        seed("d", "KASSE")
        // Numeric maximum over `<prefix><digits>` and legacy `<prefix>-<digits>` only; other numbers are ignored.
        assertEquals("K1006", write { repository.getNextEmployeeNumber("K") })
    }

    // --- list ---

    @Test
    fun `getAllEmployees excludes the device account and orders by number with paging`() {
        seed("terminal-device", "TERMINAL-DEVICE", role = "TERMINAL_DEVICE")
        seed("c", "K003")
        seed("a", "K001")
        seed("b", "K002")

        assertEquals(listOf("K001", "K002", "K003"), write { repository.getAllEmployees() }.map { it.employeeNumber })
        assertEquals(listOf("K002"), write { repository.getAllEmployees(limit = 1, offset = 1) }.map { it.employeeNumber })
    }

    @Test
    fun `getAllEmployees active false is INACTIVE only and active true is ACTIVE only`() {
        seed("a", "K001")
        seed("b", "K002", status = "INACTIVE")
        seed("c", "K003", status = "TERMINATED")
        seed("d", "K004", status = "ON_LEAVE")

        assertEquals(listOf("K002"), write { repository.getAllEmployees(active = false) }.map { it.employeeNumber })
        assertEquals(listOf("K001"), write { repository.getAllEmployees(active = true) }.map { it.employeeNumber })
        assertEquals(4, write { repository.getAllEmployees(active = null) }.size)
    }

    // --- update ---

    @Test
    fun `updateEmployee with only a pin changes the pin and updated_at alone`() {
        val id = seed("a", "K001")
        val before = read(id)

        val after = assertNotNull(write { repository.updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(pin = "9876")) })

        assertEquals("9876", after.pin)
        assertNotEquals(before.updatedAt, after.updatedAt)
        assertEquals(before.copy(pin = "9876", updatedAt = after.updatedAt), after)
        assertEquals(after, read(id))
    }

    @Test
    fun `updateEmployee applies every editable field and does not uppercase the language`() {
        val id = seed("a", "K001")
        val costCenter = UUID.randomUUID()
        exec("INSERT INTO cost_center (id, code, name, is_active) VALUES ('$costCenter', 'CC1', 'Kitchen', TRUE)")

        val after =
            assertNotNull(
                write {
                    repository.updateEmployee(
                        id,
                        EmployeeDto.UpdateEmployeeRequestDto(
                            notes = "n",
                            languagePreference = "zh",
                            employmentStatus = "ON_LEAVE",
                            trainingMode = true,
                            personnelNumber = " P1 ",
                            defaultCostCenterId = costCenter.toString(),
                        ),
                    )
                },
            )

        assertEquals("n", after.notes)
        assertEquals("zh", after.languagePreference)
        assertEquals(EmploymentStatus.ON_LEAVE, after.employmentStatus)
        assertTrue(after.trainingMode)
        assertEquals("P1", after.personnelNumber)
        assertEquals(costCenter, after.defaultCostCenterId)
    }

    @Test
    fun `updateEmployee clears notes, personnel number and cost centre on blank`() {
        val id = seed("a", "K001")
        val costCenter = UUID.randomUUID()
        exec("INSERT INTO cost_center (id, code, name, is_active) VALUES ('$costCenter', 'CC1', 'Kitchen', TRUE)")
        write {
            repository.updateEmployee(
                id,
                EmployeeDto.UpdateEmployeeRequestDto(notes = "n", personnelNumber = "P1", defaultCostCenterId = costCenter.toString()),
            )
        }

        val after =
            assertNotNull(
                write {
                    repository.updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(notes = " ", personnelNumber = " ", defaultCostCenterId = ""))
                },
            )

        assertNull(after.notes)
        assertNull(after.personnelNumber)
        assertNull(after.defaultCostCenterId)
    }

    @Test
    fun `a role change moves the group and a non-change keeps an explicit group`() {
        val created = create()
        write { repository.setPermissionGroupByCode(created.id, "MANAGER") }

        write { repository.updateEmployee(created.id, EmployeeDto.UpdateEmployeeRequestDto(notes = "edit")) }
        assertEquals("MANAGER", write { repository.getPermissionGroupCode(created.id) })

        val promoted = assertNotNull(write { repository.updateEmployee(created.id, EmployeeDto.UpdateEmployeeRequestDto(role = "ADMIN")) })
        assertEquals(EmployeeRole.ADMIN, promoted.role)
        assertEquals("ADMIN", write { repository.getPermissionGroupCode(created.id) })
    }

    @Test
    fun `updateEmployee heals an employee with no group`() {
        val id = seed("a", "K001")
        write { repository.updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(notes = "edit")) }
        assertEquals("CASHIER", write { repository.getPermissionGroupCode(id) })
    }

    @Test
    fun `an update that does not change the role keeps a legacy stored spelling`() {
        val id = seed("a", "K001", role = "cashier")
        write { repository.updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(role = "CASHIER", pin = "1111")) }
        assertEquals("cashier", storedRoleOf(id))
    }

    /**
     * The lost update the DAO never had: it wrote only the columns whose value it changed. Another
     * writer commits a deactivation (and other edits) between this update's read and its write; an
     * editor that sends the whole record back, changing only the PIN, must not revert any of them.
     */
    @Test
    fun `updateEmployee writes only what the request changes so a concurrent edit to another column survives`() {
        val id = seed("a", "K001")
        exec("UPDATE employees SET notes = 'kept' WHERE employee_id = '$id'")
        val interleaved = InterleavingEngine(engine)
        val racing = EmployeeRepositoryImpl(interleaved)
        interleaved.afterNextQuery {
            engine.driver.execute(
                null,
                "UPDATE employees SET employment_status = 'INACTIVE', notes = 'concurrent', personnel_number = 'P-9', " +
                    "training_mode = TRUE, language_preference = 'ZH' WHERE employee_id = '$id'",
                0,
            )
        }

        val after =
            assertNotNull(
                write {
                    racing.updateEmployee(
                        id,
                        EmployeeDto.UpdateEmployeeRequestDto(
                            role = "CASHIER",
                            pin = "9999",
                            notes = "kept",
                            languagePreference = "DE",
                            employmentStatus = "ACTIVE",
                            trainingMode = false,
                            personnelNumber = "",
                            defaultCostCenterId = "",
                        ),
                    )
                },
            )

        assertEquals("9999", after.pin)
        assertEquals(EmploymentStatus.INACTIVE, after.employmentStatus)
        assertEquals("concurrent", after.notes)
        assertEquals("P-9", after.personnelNumber)
        assertTrue(after.trainingMode)
        assertEquals("ZH", after.languagePreference)
    }

    @Test
    fun `updateEmployee of an unknown id is null`() {
        assertNull(write { repository.updateEmployee(UUID.randomUUID(), EmployeeDto.UpdateEmployeeRequestDto(pin = "1111")) })
    }

    @Test
    fun `a malformed cost centre id throws IllegalArgumentException`() {
        val id = seed("a", "K001")
        assertFailsWith<IllegalArgumentException> {
            write { repository.updateEmployee(id, EmployeeDto.UpdateEmployeeRequestDto(defaultCostCenterId = "not-a-uuid")) }
        }
    }

    // --- delete, last login, rotation pool, password ---

    @Test
    fun `deleteEmployee flags INACTIVE and refuses an admin or an unknown id`() {
        val cashier = seed("a", "K001")
        val admin = seed("b", "A001", role = "ADMIN")
        val unknown = UUID.randomUUID()

        write { repository.deleteEmployee(cashier, "actor") }
        assertEquals(EmploymentStatus.INACTIVE, read(cashier).employmentStatus)

        val adminError = assertFailsWith<IllegalArgumentException> { write { repository.deleteEmployee(admin, "actor") } }
        assertEquals("Cannot delete admin employee", adminError.message)
        val missing = assertFailsWith<NoSuchElementException> { write { repository.deleteEmployee(unknown, "actor") } }
        assertEquals("Employee not found: $unknown", missing.message)
    }

    @Test
    fun `updateLastLogin sets the time and throws for an unknown id`() {
        val id = seed("a", "K001")
        val login = LocalDateTime(2026, 11, 5, 12, 30, 0)
        write { repository.updateLastLogin(id, login) }
        assertEquals(login, read(id).lastLogin)

        val unknown = UUID.randomUUID()
        val error = assertFailsWith<NoSuchElementException> { write { repository.updateLastLogin(unknown, login) } }
        assertEquals("Employee not found: $unknown", error.message)
    }

    @Test
    fun `setRotationPool leaves updated_at untouched and is null for an unknown id`() {
        val id = seed("a", "K001")
        val before = read(id)

        val after = assertNotNull(write { repository.setRotationPool(id, true) })

        assertTrue(after.inRotationPool)
        assertEquals(before.updatedAt, after.updatedAt)
        assertNull(write { repository.setRotationPool(UUID.randomUUID(), true) })
    }

    @Test
    fun `updatePasswordHash replaces the hash only`() {
        val id = seed("a", "K001")
        val before = read(id)
        assertTrue(write { repository.updatePasswordHash(id, "new-hash") })
        assertEquals(before.copy(passwordHash = "new-hash"), read(id))
        assertFalse(write { repository.updatePasswordHash(UUID.randomUUID(), "x") })
    }

    // --- permission group pointer ---

    @Test
    fun `setPermissionGroupByCode replaces the group and refuses an unknown code`() {
        val id = seed("a", "K001")
        assertNull(write { repository.getPermissionGroupCode(id) })
        assertTrue(write { repository.setPermissionGroupByCode(id, "MANAGER") })
        assertTrue(write { repository.setPermissionGroupByCode(id, "CASHIER") })
        assertEquals("CASHIER", write { repository.getPermissionGroupCode(id) })

        assertFalse(write { repository.setPermissionGroupByCode(id, "NOPE") })
        assertEquals("CASHIER", write { repository.getPermissionGroupCode(id) })
    }

    @Test
    fun `findPermissionGroup returns code and name`() {
        assertEquals("ADMIN" to "Group ADMIN", write { repository.findPermissionGroup("ADMIN") })
        assertNull(write { repository.findPermissionGroup("admin") })
    }

    // --- counts, numbers, device-account adoption ---

    @Test
    fun `countActiveAdmins and countByRole count exact stored roles`() {
        seed("a", "A001", role = "ADMIN")
        seed("b", "A002", role = "ADMIN", status = "INACTIVE")
        seed("c", "A003", role = "admin")
        seed("d", "K001")

        assertEquals(1L, write { repository.countActiveAdmins() })
        assertEquals(2L, write { repository.countByRole(EmployeeRole.ADMIN) })
        assertEquals(1L, write { repository.countByRole(EmployeeRole.CASHIER) })
        assertEquals(0L, write { repository.countByRole(EmployeeRole.MANAGER) })
    }

    @Test
    fun `employeeNumbersByIds maps the ids that exist`() {
        val a = seed("a", "K001")
        val b = seed("b", "K002")
        assertEquals(mapOf(a to "K001", b to "K002"), write { repository.employeeNumbersByIds(listOf(a, b, UUID.randomUUID())) })
        assertEquals(emptyMap(), write { repository.employeeNumbersByIds(emptyList()) })
    }

    @Test
    fun `findOldestByStoredRole matches the exact string and skips a legacy spelling`() {
        // The BASIC_EMPLOYEE row is older and reads as TERMINAL_DEVICE, but is not the stored string.
        seed("legacy", "B001", role = "BASIC_EMPLOYEE")
        exec("UPDATE employees SET created_at = '2020-01-01T00:00:00.000000' WHERE username = 'legacy'")
        seed("t2", "T002", role = "TERMINAL_DEVICE")
        val first = seed("t1", "T001", role = "TERMINAL_DEVICE")
        exec("UPDATE employees SET created_at = '2021-01-01T00:00:00.000000' WHERE employee_id = '$first'")

        assertEquals(first, write { repository.findOldestByStoredRole("TERMINAL_DEVICE") }?.id)
        assertNull(write { repository.findOldestByStoredRole("MANAGER") })
    }

    @Test
    fun `renameAccount and insertDeviceAccount write the device account`() {
        val id = write { repository.insertDeviceAccount("terminal-device", "TERMINAL-DEVICE") }
        val device = read(id)
        assertEquals("terminal-device", device.username)
        assertEquals("", device.passwordHash)
        assertEquals("TERMINAL-DEVICE", device.employeeNumber)
        assertEquals(EmployeeRole.TERMINAL_DEVICE, device.role)
        assertEquals("TERMINAL_DEVICE", storedRoleOf(id))
        assertEquals(EmploymentStatus.ACTIVE, device.employmentStatus)
        assertEquals("DE", device.languagePreference)
        assertFalse(device.trainingMode)
        assertFalse(device.inRotationPool)
        assertNull(device.pin)
        assertNull(write { repository.getPermissionGroupCode(id) })

        val adopted = seed("old-station", "T009", role = "TERMINAL_DEVICE")
        val before = read(adopted)
        write { repository.renameAccount(adopted, "renamed", "T-RENAMED") }
        val after = read(adopted)
        assertEquals("renamed", after.username)
        assertEquals("T-RENAMED", after.employeeNumber)
        assertNotEquals(before.updatedAt, after.updatedAt)
    }

    @Test
    fun `deleteAll deletes every row and returns the count`() {
        create()
        seed("b", "K002")
        assertEquals(2, write { repository.deleteAll() })
        assertTrue(write { repository.getAllEmployees() }.isEmpty())
    }

    // --- legacy role strings ---

    @Test
    fun `legacy role strings read leniently and the rotation pool compares the stored string`() {
        val basic = seed("basic", "B001", role = "BASIC_EMPLOYEE", pooled = true)
        val terminal = seed("term", "B002", role = "TERMINAL", pooled = true)
        val lower = seed("lower", "B003", role = "cashier", pooled = true)
        val bogus = seed("bogus", "B004", role = "BOGUS")
        val device = seed("device", "B005", role = "TERMINAL_DEVICE", pooled = true)

        assertEquals(EmployeeRole.TERMINAL_DEVICE, read(basic).role)
        assertEquals(EmployeeRole.TERMINAL_DEVICE, read(terminal).role)
        assertEquals(EmployeeRole.CASHIER, read(lower).role)
        assertEquals(EmployeeRole.TERMINAL_DEVICE, read(bogus).role)

        val pool = write { repository.getActiveRotationPool() }.map { it.id }
        assertEquals(listOf(basic, terminal, lower), pool)
        assertFalse(device in pool)
    }

    @Test
    fun `the rotation pool holds active pooled employees only`() {
        val active = seed("a", "K001", pooled = true)
        seed("b", "K002", status = "INACTIVE", pooled = true)
        seed("c", "K003")
        assertEquals(listOf(active), write { repository.getActiveRotationPool() }.map { it.id })
    }

    // --- personnel-record join and redaction ---

    @Test
    fun `the personnel name is joined over info_id and a detached row falls back to the username`() {
        val id = seed("ada", "K001")
        assertEquals("ada", read(id).fullName)
        assertFalse(read(id).hasEmployeeInfo)

        val infoId =
            write {
                engine.driver.execute(
                    null,
                    "INSERT INTO employee_info (employee_id, first_name, last_name, created_at, updated_at) " +
                        "VALUES ('$id', 'Ada', 'Lovelace', '2026-11-05T10:00:00.000000', '2026-11-05T10:00:00.000000')",
                    0,
                )
                engine.sql.lastInsertId().toInt()
            }
        // Raw SQL: EmployeeInfoRepository.createEmployeeInfo is the only writer of info_id in main code.
        exec("UPDATE employees SET info_id = $infoId WHERE employee_id = '$id'")

        val linked = read(id)
        assertEquals(infoId, linked.infoId)
        assertTrue(linked.hasEmployeeInfo)
        assertEquals("Ada", linked.infoFirstName)
        assertEquals("Lovelace", linked.infoLastName)
        assertEquals("Ada Lovelace", linked.fullName)

        exec("UPDATE employees SET info_id = NULL WHERE employee_id = '$id'")
        assertEquals("ada", read(id).fullName)
    }

    @Test
    fun `toString masks the password hash, the pin and the notes`() {
        val record = create().copy(notes = "private remark about ada")
        val text = record.toString()
        assertFalse("hashed-secret" in text, text)
        assertFalse("private remark" in text, text)
        assertTrue("notes=***" in text, text)
        assertFalse("pin=1234" in text, text)
        assertTrue("pin=***" in text, text)
        assertTrue("passwordHash=***" in text, text)
        assertTrue("username=ada" in text, text)
    }
}
