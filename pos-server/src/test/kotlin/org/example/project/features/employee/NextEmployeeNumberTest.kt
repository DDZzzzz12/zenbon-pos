package org.example.project.features.employee

import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `getNextEmployeeNumber` counts only `<prefix><digits>` numbers and takes their numeric maximum.
 *
 * The shared device account is numbered `TERMINAL-DEVICE`, which starts with `T`, sorts above every
 * `T001` as text and has no numeric tail — it used to win the text ordering, parse to 0 and offer
 * `T001` forever, so the second `T` employee failed on the unique number.
 */
@Tag("testdb")
@DisplayName("Next employee number")
class NextEmployeeNumberTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun nextNumber(prefix: String): String = db.seed.read { db.seed.repository<EmployeeRepository>().getNextEmployeeNumber(prefix) }

    private fun createWithNextNumber(
        prefix: String,
        username: String,
    ): String {
        val number = nextNumber(prefix)
        db.seed.employee(EmployeeRole.TERMINAL_DEVICE, number, username)
        return number
    }

    @Test
    fun `two T employees get distinct numbers while the terminal-device row exists`() {
        val first = createWithNextNumber("T", "t_first")
        val second = createWithNextNumber("T", "t_second")

        assertEquals("T001", first)
        assertEquals("T002", second)
    }

    @Test
    fun `the numeric maximum wins over the text maximum and legacy dashed numbers count`() {
        db.seed.cashier(employeeNumber = "K099", username = "k99")
        db.seed.cashier(employeeNumber = "K100", username = "k100")
        db.seed.cashier(employeeNumber = "K-150", username = "k150")
        db.seed.cashier(employeeNumber = "KASSE", username = "kasse")

        assertEquals("K151", nextNumber("K"))
    }

    @Test
    fun `a three-digit maximum is not beaten by a shorter number that sorts higher as text`() {
        db.seed.cashier(employeeNumber = "K9", username = "k9")
        db.seed.cashier(employeeNumber = "K100", username = "k100")

        assertEquals("K101", nextNumber("K"))
    }
}
