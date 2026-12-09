package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.BillRef
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** E2E-2026-09-18 #20: an employee's bill count counts sales, not the storno pair. */
@Tag("testdb")
class StatisticsEmployeeBillCountTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val start = LocalDate(2026, 9, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 9, 30).atTime(23, 59, 59)
    private val at = LocalDate(2026, 9, 18).atTime(12, 0, 0)

    @Test
    fun `a cancelled bill and its reversal do not count as sales`() =
        testDbApp(setupData = { scope ->
            db = scope

            db.seed.shop()
            val tws = db.seed.tableWithSessionRef("SBC")

            fun bill(
                number: String,
                amount: String,
                configure: BillRef.() -> Unit = {},
            ) = db.seed
                .billRow(
                    "employee_id" to tws.session.employeeId,
                    "table_session" to tws.session.id,
                    "bill_number" to number,
                    "bill_amount" to BigDecimal(amount),
                    "paid_amount" to BigDecimal(amount),
                    "start_time" to at,
                    "end_time" to at,
                    "is_training" to false,
                ).apply(configure)
            bill("SBC-1", "10.00")
            val cancelled = bill("SBC-2", "20.00") { deletingReason = "Falsch gebucht" }
            bill("SBC-3", "-20.00") { deletedBill = cancelled }
        }) { _, _ ->
            val groups =
                db.seed.read {
                    repo.getPaginatedEmployeeGroups(start, end, null, 0, 50, StatisticsDto.StatisticsSortOption.RECENT, false, null)
                }

            assertEquals(1, groups.employeeGroups.single().billCount)
        }
}
