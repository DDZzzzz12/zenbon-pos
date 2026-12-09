package org.example.project.features.employee

import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** On TestDb. */
@Tag("testdb")
@DisplayName("Employee roster order")
class EmployeeListOrderTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun seedThree() {
        db.seed.cashier(employeeNumber = "E030", username = "c30")
        db.seed.cashier(employeeNumber = "E010", username = "c10")
        db.seed.manager(employeeNumber = "E020", username = "m20")
    }

    @Test
    fun `getAllEmployees returns employees by employee number whatever order they were created in`() {
        seedThree()

        val numbers =
            db.seed.read {
                db.seed
                    .repository<EmployeeRepository>()
                    .getAllEmployees()
                    .map { it.employeeNumber }
            }

        assertEquals(listOf("E010", "E020", "E030"), numbers)
    }

    @Test
    fun `paging follows the same order`() {
        seedThree()

        val page =
            db.seed.read {
                db.seed
                    .repository<EmployeeRepository>()
                    .getAllEmployees(limit = 2, offset = 1)
                    .map { it.employeeNumber }
            }

        assertEquals(listOf("E020", "E030"), page)
    }
}
