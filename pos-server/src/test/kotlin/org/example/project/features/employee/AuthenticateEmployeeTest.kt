package org.example.project.features.employee

import kotlinx.coroutines.runBlocking
import org.example.project.features.employee.data.service.EmployeeServiceImpl
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.platform.employeeService
import org.example.project.testutils.seed.platform.inactiveEmployee
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * `authenticateEmployee` reads the row, verifies the password outside any transaction, then stamps
 * `last_login` in a write transaction. The response it returns is the row as it stands after that write. On TestDb.
 */
@Tag("testdb")
@DisplayName("Employee authentication")
class AuthenticateEmployeeTest {
    private lateinit var db: TestDbScope
    private lateinit var employees: EmployeeServiceImpl
    private lateinit var repository: EmployeeRepository

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        repository = db.seed.repository()
        employees = db.employeeService()
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `the response carries the last login and updated_at the login just wrote`() =
        runBlocking {
            val cashier = db.seed.cashier()
            assertNull(
                db.engine.transactor
                    .run { repository.getEmployeeById(cashier.id) }
                    ?.lastLogin,
            )

            val response = assertNotNull(employees.authenticateEmployee("cashier", TestSeed.DEFAULT_PASSWORD))

            val stored = assertNotNull(db.engine.transactor.run { repository.getEmployeeById(cashier.id) })
            assertNotNull(response.lastLogin, "the login's own last_login")
            assertEquals(stored.lastLogin, response.lastLogin)
            assertEquals(stored.updatedAt, response.updatedAt)
        }

    @Test
    fun `a wrong password writes no last login and an inactive employee is refused`() =
        runBlocking {
            val cashier = db.seed.cashier()
            val inactive = db.seed.inactiveEmployee()

            assertNull(employees.authenticateEmployee("cashier", "wrong-password"))
            assertNull(
                db.engine.transactor
                    .run { repository.getEmployeeById(cashier.id) }
                    ?.lastLogin,
            )

            assertNull(employees.authenticateEmployee(inactive.username, TestSeed.DEFAULT_PASSWORD))
            assertNull(
                db.engine.transactor
                    .run { repository.getEmployeeById(inactive.id) }
                    ?.lastLogin,
            )
        }
}
