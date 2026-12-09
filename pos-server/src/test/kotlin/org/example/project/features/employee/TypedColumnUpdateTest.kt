package org.example.project.features.employee

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.employee.EmployeeInfoDto
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.timetracking.domain.repository.CostCenterRepository
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The `CASE WHEN :setX THEN :x ELSE col END` update path writes typed, non-null values.
 *
 * Written for H2 in PostgreSQL mode (the server's engine in `:pos-server:test` then), where a typed bind inside a CASE
 * (a UUID, a DATE, a DECIMAL) had to reach its column. Since step 5 it runs on the TestDb Postgres engine, through the
 * server's own repositories. Each case writes a value through the path, reads the row back, then clears it again.
 */
@Tag("testdb")
@DisplayName("The CASE WHEN update path writes typed values")
class TypedColumnUpdateTest {
    private lateinit var db: TestDbScope
    private lateinit var tx: Transactor
    private lateinit var employees: EmployeeRepository
    private lateinit var infos: EmployeeInfoRepository
    private lateinit var costCenters: CostCenterRepository
    private lateinit var employeeId: UUID

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        tx = db.engine.transactor
        employees = db.seed.repository()
        infos = db.seed.repository()
        costCenters = db.seed.repository()
        employeeId = db.seed.cashier().id
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `updateEmployee writes a cost centre UUID and clears it again`() =
        runBlocking {
            val center = tx.run(write = true) { costCenters.create("KST-100", "Küche", isActive = true) }

            val written =
                tx.run(write = true) {
                    employees.updateEmployee(employeeId, EmployeeDto.UpdateEmployeeRequestDto(defaultCostCenterId = center.id.toString()))
                }
            assertEquals(center.id, assertNotNull(written).defaultCostCenterId)
            assertEquals(center.id, tx.run { employees.getEmployeeById(employeeId) }?.defaultCostCenterId)

            tx.run(write = true) { employees.updateEmployee(employeeId, EmployeeDto.UpdateEmployeeRequestDto(defaultCostCenterId = "")) }
            assertNull(tx.run { employees.getEmployeeById(employeeId) }?.defaultCostCenterId)
        }

    @Test
    fun `updateEmployeeInfo writes a hire date and a salary and clears them again`() =
        runBlocking {
            val info =
                tx.run(write = true) {
                    infos.createEmployeeInfo(EmployeeInfoDto.CreateEmployeeInfoRequestDto(employeeId.toString(), "Klara", "Kern"))
                }
            assertNull(info.hireDate)
            assertNull(info.salary)

            tx.run(write = true) {
                infos.updateEmployeeInfo(
                    info.id,
                    EmployeeInfoDto.UpdateEmployeeInfoRequestDto(hireDate = "2024-03-15", salary = "3100.75", hourlyRate = "15.50"),
                )
            }
            val stored = assertNotNull(tx.run { infos.getEmployeeInfoById(info.id) })
            assertEquals(LocalDate(2024, 3, 15), stored.hireDate)
            assertEquals("3100.75", stored.salary?.toPlainString())
            assertEquals("15.50", stored.hourlyRate?.toPlainString())

            tx.run(write = true) {
                infos.updateEmployeeInfoByEmployeeId(employeeId, EmployeeInfoDto.UpdateEmployeeInfoRequestDto(hireDate = "", salary = ""))
            }
            val cleared = assertNotNull(tx.run { infos.getEmployeeInfoById(info.id) })
            assertNull(cleared.hireDate)
            assertNull(cleared.salary)
            assertEquals("15.50", cleared.hourlyRate?.toPlainString(), "a field the request leaves null keeps its value")
        }
}
