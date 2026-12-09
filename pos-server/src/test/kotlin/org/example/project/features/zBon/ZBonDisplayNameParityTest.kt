package org.example.project.features.zBon

import kotlinx.datetime.LocalDateTime
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.features.zBon.mapper.zBonDisplayName
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.execSql
import org.example.project.testutils.seed.platform.linkedEmployeeInfo
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `EmployeeRecord.zBonDisplayName()` names an employee as the entity overload it replaced did, on the same rows: the
 * device account by its internal label (even with a personnel record), a person by the personnel record's "first last", one without a record (or
 * whose `info_id` points at no row) by the username, and a name that reads "Unknown" by the employee number.
 */
@Tag("testdb")
class ZBonDisplayNameParityTest {
    @Test
    fun `record and entity display names agree`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val seed = db.seed
            val device = seed.employeeByUsername(TerminalEmployee.USERNAME).id
            val named = seed.cashier(employeeNumber = "PAR001", username = "par_named").id
            val unnamed = seed.cashier(employeeNumber = "PAR002", username = "par_unnamed").id
            val dangling = seed.cashier(employeeNumber = "PAR003", username = "par_dangling").id
            val unknown = seed.cashier(employeeNumber = "PAR004", username = "Unknown").id
            val blank = seed.cashier(employeeNumber = "PAR005", username = "par_blank").id
            seed.linkedEmployeeInfo(named, first = "Klara", last = "Kern", stamp = STAMP)
            seed.linkedEmployeeInfo(blank, first = "", last = "", stamp = STAMP)
            seed.linkedEmployeeInfo(device, first = "Gerät", last = "Eins", stamp = STAMP)
            danglingInfoId(db, dangling)

            val expected =
                mapOf(
                    device to TerminalEmployee.DISPLAY_NAME,
                    named to "Klara Kern",
                    unnamed to "par_unnamed",
                    dangling to "par_dangling",
                    unknown to "PAR004",
                    blank to " ",
                )
            expected.forEach { (id, name) ->
                val record = seed.read { seed.repository<EmployeeRepository>().getEmployeeById(id)!!.zBonDisplayName() }
                assertEquals(name, record, "employee $id")
            }
        }

    /**
     * `employees.info_id` pointing at no `employee_info` row: only reachable without the foreign key. H2 switched
     * referential integrity off for the one update; on Postgres the constraint is dropped in this test's own database.
     */
    private fun danglingInfoId(
        db: TestDbScope,
        employee: UUID,
    ) {
        db.execSql("ALTER TABLE employees DROP CONSTRAINT fk_employees_info_id__employee_info_id")
        db.execSql("UPDATE employees SET info_id = $DANGLING_INFO_ID WHERE employee_id = '$employee'")
    }

    private companion object {
        val STAMP: LocalDateTime = LocalDateTime.parse("2026-10-01T10:00")
        const val DANGLING_INFO_ID = 987_654
    }
}
