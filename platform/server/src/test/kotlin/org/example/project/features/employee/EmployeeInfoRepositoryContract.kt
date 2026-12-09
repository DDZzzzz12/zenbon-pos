package org.example.project.features.employee

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.example.project.core.domain.dto.employee.EmployeeInfoDto
import org.example.project.core.domain.enums.employee.ContractedHoursPeriod
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.insertEmployee
import org.example.project.features.employee.data.repository.EmployeeInfoRepositoryImpl
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.mapper.toResponseDto
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [EmployeeInfoRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Employees are seeded with raw SQL
 * ([insertEmployee]); every call runs inside the engine's own write transaction.
 */
abstract class EmployeeInfoRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: EmployeeInfoRepository
    private lateinit var employees: EmployeeRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = EmployeeInfoRepositoryImpl(engine)
        employees = EmployeeRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun exec(sql: String) = write { engine.driver.execute(null, sql, 0) }

    private fun queryLong(sql: String): Long? =
        write {
            engine.driver
                .executeQuery(
                    null,
                    sql,
                    { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
                    0,
                ).value
        }

    private fun employee(
        username: String,
        number: String,
    ): UUID {
        val id = UUID.randomUUID()
        write { insertEmployee(engine.driver, id, username, number) }
        return id
    }

    private fun create(
        employeeId: UUID,
        firstName: String = "Ada",
        lastName: String = "Lovelace",
        email: String? = null,
        country: String? = null,
        hourlyRate: String? = null,
        salary: String? = null,
    ) = write {
        repository.createEmployeeInfo(
            EmployeeInfoDto.CreateEmployeeInfoRequestDto(
                employeeId = employeeId.toString(),
                firstName = firstName,
                lastName = lastName,
                email = email,
                country = country,
                hourlyRate = hourlyRate,
                salary = salary,
            ),
        )
    }

    @Test
    fun `create stores every field, links the employee and reads back at column scale`() {
        val e = employee("ada", "K001")
        val created =
            write {
                repository.createEmployeeInfo(
                    EmployeeInfoDto.CreateEmployeeInfoRequestDto(
                        employeeId = e.toString(),
                        firstName = "Ada",
                        lastName = "Lovelace",
                        email = "ada@example.com",
                        phoneNumber = "0151",
                        street = "Main 1",
                        city = "London",
                        state = "LDN",
                        zipCode = "N1",
                        country = "GB",
                        dateOfBirth = "1990-12-10",
                        hireDate = "2024-01-02",
                        jobTitle = "Engineer",
                        hourlyRate = "12.5",
                        salary = null,
                        contractedHours = "40",
                        contractedHoursPeriod = ContractedHoursPeriod.MONTHLY,
                    ),
                )
            }

        val read = assertNotNull(write { repository.getEmployeeInfoById(created.id) })
        assertEquals(created, read)
        assertEquals(e, read.employeeId)
        assertEquals("Ada", read.firstName)
        assertEquals("Lovelace", read.lastName)
        assertEquals("ada@example.com", read.email)
        assertEquals("0151", read.phoneNumber)
        assertEquals("Main 1", read.street)
        assertEquals("London", read.city)
        assertEquals("LDN", read.state)
        assertEquals("N1", read.zipCode)
        assertEquals("GB", read.country)
        assertEquals(LocalDate(1990, 12, 10), read.dateOfBirth)
        assertEquals(LocalDate(2024, 1, 2), read.hireDate)
        assertEquals("Engineer", read.jobTitle)
        assertTrue(Decimal.parse("12.50").equalsExact(assertNotNull(read.hourlyRate)))
        assertNull(read.salary)
        assertTrue(Decimal.parse("40.00").equalsExact(assertNotNull(read.contractedHours)))
        assertEquals(ContractedHoursPeriod.MONTHLY, read.contractedHoursPeriod)
        assertEquals(read.createdAt, read.updatedAt)
        assertEquals("Ada Lovelace", read.fullName)
        assertEquals(40.0 / (52.0 / 12.0), read.contractedWeeklyHours)
        assertEquals("12.50", read.toResponseDto().hourlyRate)
        assertEquals("40.00", read.toResponseDto().contractedHours)

        val linked = assertNotNull(write { employees.getEmployeeById(e) })
        assertEquals(created.id, linked.infoId)
        assertEquals("Ada Lovelace", linked.fullName)
        assertEquals(read, write { repository.getEmployeeInfoByEmployeeId(e) })
    }

    @Test
    fun `create stores a null country as NULL and junk dates and decimals as NULL`() {
        val e = employee("ada", "K001")
        val created =
            write {
                repository.createEmployeeInfo(
                    EmployeeInfoDto.CreateEmployeeInfoRequestDto(
                        employeeId = e.toString(),
                        firstName = "Ada",
                        lastName = "Lovelace",
                        dateOfBirth = "not-a-date",
                        hourlyRate = "junk",
                    ),
                )
            }
        assertNull(created.country)
        assertNull(created.dateOfBirth)
        assertNull(created.hourlyRate)
        assertNull(created.contractedHoursPeriod)
        assertNull(created.contractedWeeklyHours)
        assertEquals(1L, queryLong("SELECT COUNT(*) FROM employee_info WHERE country IS NULL"))
    }

    @Test
    fun `a second create for the same employee is refused`() {
        val e = employee("ada", "K001")
        create(e)
        val failure = assertFailsWith<IllegalStateException> { create(e, firstName = "Other") }
        assertEquals("Employee info already exists for employee: $e", failure.message)
        assertEquals(1L, write { repository.getEmployeeInfoCount() })
    }

    @Test
    fun `create for an unknown employee is refused`() {
        val unknown = UUID.randomUUID()
        val failure = assertFailsWith<NoSuchElementException> { create(unknown) }
        assertEquals("Employee not found: $unknown", failure.message)
        assertEquals(0L, write { repository.getEmployeeInfoCount() })
    }

    @Test
    fun `create validates the request`() {
        val e = employee("ada", "K001")
        assertFailsWith<IllegalArgumentException> { create(e, firstName = " ") }
        assertEquals(0L, write { repository.getEmployeeInfoCount() })
    }

    @Test
    fun `update by employee id clears blank strings and junk decimals and keeps the rest`() {
        val e = employee("ada", "K001")
        val created = create(e, email = "ada@example.com", country = "DE", salary = "30000")
        val updated =
            assertNotNull(
                write {
                    repository.updateEmployeeInfoByEmployeeId(
                        e,
                        EmployeeInfoDto.UpdateEmployeeInfoRequestDto(email = "", salary = "junk", city = "Berlin"),
                    )
                },
            )
        assertNull(updated.email)
        assertNull(updated.salary)
        assertEquals("Berlin", updated.city)
        assertEquals("Ada", updated.firstName)
        assertEquals("Lovelace", updated.lastName)
        assertEquals("DE", updated.country)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals(updated, write { repository.getEmployeeInfoById(created.id) })
    }

    @Test
    fun `update by id applies every field and stamps updated_at`() {
        val e = employee("ada", "K001")
        val created = create(e)
        exec("UPDATE employee_info SET updated_at = '2020-01-01T00:00:00.000000'")
        val updated =
            assertNotNull(
                write {
                    repository.updateEmployeeInfo(
                        created.id,
                        EmployeeInfoDto.UpdateEmployeeInfoRequestDto(
                            firstName = "Grace",
                            lastName = "Hopper",
                            phoneNumber = "0170",
                            state = "NY",
                            zipCode = "10001",
                            dateOfBirth = "1906-12-09",
                            hireDate = "",
                            jobTitle = "Admiral",
                            hourlyRate = "20",
                            contractedHours = "38.5",
                            contractedHoursPeriod = ContractedHoursPeriod.WEEKLY,
                        ),
                    )
                },
            )
        assertEquals("Grace Hopper", updated.fullName)
        assertEquals("0170", updated.phoneNumber)
        assertEquals("NY", updated.state)
        assertEquals("10001", updated.zipCode)
        assertEquals(LocalDate(1906, 12, 9), updated.dateOfBirth)
        assertNull(updated.hireDate)
        assertEquals("Admiral", updated.jobTitle)
        assertTrue(Decimal.parse("20.00").equalsExact(assertNotNull(updated.hourlyRate)))
        assertEquals(38.5, updated.contractedWeeklyHours)
        assertTrue(updated.updatedAt.year > 2020)
        assertEquals("Grace Hopper", assertNotNull(write { employees.getEmployeeById(e) }).fullName)
    }

    @Test
    fun `update of an unknown id returns null`() {
        val dto = EmployeeInfoDto.UpdateEmployeeInfoRequestDto(city = "Berlin")
        assertNull(write { repository.updateEmployeeInfo(4711, dto) })
        assertNull(write { repository.updateEmployeeInfoByEmployeeId(UUID.randomUUID(), dto) })
    }

    @Test
    fun `update validates the request`() {
        val e = employee("ada", "K001")
        create(e)
        assertFailsWith<IllegalArgumentException> {
            write { repository.updateEmployeeInfoByEmployeeId(e, EmployeeInfoDto.UpdateEmployeeInfoRequestDto(firstName = "")) }
        }
    }

    @Test
    fun `delete by id detaches the employee, then removes the row`() {
        val e = employee("ada", "K001")
        val created = create(e)
        write { repository.deleteEmployeeInfo(created.id) }
        assertNull(write { repository.getEmployeeInfoById(created.id) })
        val detached = assertNotNull(write { employees.getEmployeeById(e) })
        assertNull(detached.infoId)
        assertEquals("ada", detached.fullName)
    }

    @Test
    fun `delete by employee id detaches the employee, then removes the row`() {
        val e = employee("ada", "K001")
        create(e)
        write { repository.deleteEmployeeInfoByEmployeeId(e) }
        assertNull(write { repository.getEmployeeInfoByEmployeeId(e) })
        assertNull(assertNotNull(write { employees.getEmployeeById(e) }).infoId)
        assertFalse(write { repository.employeeInfoExists(e) })
    }

    @Test
    fun `delete of an unknown record throws with the documented text`() {
        val byId = assertFailsWith<NoSuchElementException> { write { repository.deleteEmployeeInfo(4711) } }
        assertEquals("EmployeeInfo not found: 4711", byId.message)
        val unknown = UUID.randomUUID()
        val byEmployee = assertFailsWith<NoSuchElementException> { write { repository.deleteEmployeeInfoByEmployeeId(unknown) } }
        assertEquals("EmployeeInfo not found for employee: $unknown", byEmployee.message)
    }

    @Test
    fun `search is case insensitive, skips inactive employees unless asked, and is ordered`() {
        val a = employee("a", "K001")
        val b = employee("b", "K002")
        val c = employee("c", "K003")
        val d = employee("d", "K004")
        val first = create(a, firstName = "ADA", lastName = "One")
        val second = create(b, firstName = "Bob", lastName = "Adams")
        val inactive = create(c, firstName = "Adalbert", lastName = "Three")
        create(d, firstName = "Zed", lastName = "Nobody")
        exec("UPDATE employees SET employment_status = 'INACTIVE' WHERE employee_id = '$c'")

        assertEquals(listOf(first.id, second.id), write { repository.searchEmployeeInfoByName("ada") }.map { it.id })
        assertEquals(
            listOf(first.id, second.id, inactive.id),
            write { repository.searchEmployeeInfoByName("ada", includeInactive = true) }.map { it.id },
        )
        assertEquals(listOf(second.id), write { repository.searchEmployeeInfoByName("ada", limit = 1, offset = 1) }.map { it.id })
    }

    @Test
    fun `getAll pages in id order and the counts agree`() {
        val ids = (1..3).map { create(employee("u$it", "K00$it"), firstName = "N$it").id }
        assertEquals(ids, write { repository.getAllEmployeeInfo() }.map { it.id })
        assertEquals(ids.drop(1).take(1), write { repository.getAllEmployeeInfo(limit = 1, offset = 1) }.map { it.id })
        assertEquals(3L, write { repository.getEmployeeInfoCount() })
    }

    @Test
    fun `display names join first and last name and skip blank names`() {
        val full = employee("full", "K001")
        val lastOnly = employee("last", "K002")
        val blank = employee("blank", "K003")
        val none = employee("none", "K004")
        create(full)
        create(lastOnly, firstName = "X", lastName = "Solo")
        create(blank, firstName = "Y", lastName = "Z")
        exec("UPDATE employee_info SET first_name = '' WHERE employee_id = '$lastOnly'")
        exec("UPDATE employee_info SET first_name = ' ', last_name = '' WHERE employee_id = '$blank'")

        assertEquals(
            mapOf(full to "Ada Lovelace", lastOnly to "Solo"),
            write { repository.displayNamesByEmployeeIds(listOf(full, lastOnly, blank, none)) },
        )
        assertEquals(emptyMap(), write { repository.displayNamesByEmployeeIds(emptyList()) })
    }

    @Test
    fun `a duplicate email is a unique violation`() {
        create(employee("a", "K001"), email = "same@example.com")
        val other = employee("b", "K002")
        val failure = assertFailsWith<Throwable> { create(other, email = "same@example.com") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `exists reflects the record`() {
        val e = employee("ada", "K001")
        assertFalse(write { repository.employeeInfoExists(e) })
        create(e)
        assertTrue(write { repository.employeeInfoExists(e) })
    }

    /**
     * The lost update a full-row write has: another writer commits between this update's read and its
     * write. An editor that sends the record back (some fields echoed, some omitted), changing only the
     * first name, must not revert the concurrent edits; untouched columns are kept as stored at write time.
     */
    @Test
    fun `an update writes only what the request changes so a concurrent edit to another column survives`() {
        val e = employee("ada", "K001")
        val created =
            write {
                repository.createEmployeeInfo(
                    EmployeeInfoDto.CreateEmployeeInfoRequestDto(
                        employeeId = e.toString(),
                        firstName = "Ada",
                        lastName = "Lovelace",
                        email = "ada@example.com",
                        city = "London",
                        state = "LDN",
                        dateOfBirth = "1990-12-10",
                        hourlyRate = "12.5",
                        contractedHoursPeriod = ContractedHoursPeriod.WEEKLY,
                    ),
                )
            }
        val interleaved = InterleavingEngine(engine)
        val racing = EmployeeInfoRepositoryImpl(interleaved)
        interleaved.afterNextQuery {
            engine.driver.execute(
                null,
                "UPDATE employee_info SET last_name = 'Byron', email = 'byron@example.com', city = 'Paris', " +
                    "\"state\" = 'IDF', date_of_birth = '1985-01-01', hourly_rate = '30.00', job_title = 'Analyst', " +
                    "contracted_hours_period = 'MONTHLY' WHERE employee_info_id = ${created.id}",
                0,
            )
        }

        val after =
            assertNotNull(
                write {
                    racing.updateEmployeeInfoByEmployeeId(
                        e,
                        EmployeeInfoDto.UpdateEmployeeInfoRequestDto(
                            firstName = "Augusta",
                            lastName = "Lovelace",
                            email = "ada@example.com",
                            city = "London",
                            dateOfBirth = "1990-12-10",
                            hourlyRate = "12.50",
                            jobTitle = "",
                            contractedHoursPeriod = ContractedHoursPeriod.WEEKLY,
                        ),
                    )
                },
            )

        assertEquals("Augusta", after.firstName)
        assertEquals("Byron", after.lastName)
        assertEquals("byron@example.com", after.email)
        assertEquals("Paris", after.city)
        assertEquals("IDF", after.state)
        assertEquals(LocalDate(1985, 1, 1), after.dateOfBirth)
        assertTrue(Decimal.parse("30.00").equalsExact(assertNotNull(after.hourlyRate)))
        assertEquals("Analyst", after.jobTitle)
        assertEquals(ContractedHoursPeriod.MONTHLY, after.contractedHoursPeriod)
    }

    @Test
    fun `toString masks pay, date of birth, home address and private contact details`() {
        val e = employee("ada", "K001")
        val record =
            write {
                repository.createEmployeeInfo(
                    EmployeeInfoDto.CreateEmployeeInfoRequestDto(
                        employeeId = e.toString(),
                        firstName = "Ada",
                        lastName = "Lovelace",
                        email = "secret-mail@example.com",
                        phoneNumber = "0151999",
                        street = "Secret Street 7",
                        city = "Secretville",
                        state = "SecretState",
                        zipCode = "99999",
                        country = "GB",
                        dateOfBirth = "1990-12-10",
                        hireDate = "2024-01-02",
                        jobTitle = "Engineer",
                        hourlyRate = "12.5",
                        contractedHours = "40",
                    ),
                )
            }
        val text = record.toString()
        listOf("secret-mail", "0151999", "Secret Street", "Secretville", "SecretState", "99999", "1990-12-10", "12.5")
            .forEach { assertFalse(it in text, "'$it' leaked: $text") }
        listOf("email", "phoneNumber", "dateOfBirth", "street", "city", "state", "zipCode", "country", "hourlyRate", "salary")
            .forEach { assertTrue("$it=***" in text, "$it not masked: $text") }
        assertTrue("firstName=Ada" in text, text)
        assertTrue("lastName=Lovelace" in text, text)
        assertTrue("jobTitle=Engineer" in text, text)
    }
}
